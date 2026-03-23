package com.example.driver_imu

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import org.pytorch.IValue
import org.pytorch.LiteModuleLoader
import org.pytorch.Module
import org.pytorch.Tensor
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.LinkedList
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.exp
import kotlin.math.max

class DrivingTestActivity : AppCompatActivity(), SensorEventListener {

    private val TAG = "DrivingTestActivity"

    enum class RunMode {
        IDLE,
        INFERENCE
    }

    data class BatterySnapshot(
        val batteryPct: Double?,
        val isCharging: Boolean,
        val plugType: Int,
        val currentNowUa: Int?,
        val currentAvgUa: Int?,
        val chargeCounterUah: Int?,
        val energyCounterNwh: Long?
    )

    // 센서
    private lateinit var sensorManager: SensorManager
    private var gyroscopeSensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private val gyroscopeValues = FloatArray(3)
    private val accelerometerValues = FloatArray(3)

    // UI
    private lateinit var resultTextView: TextView
    private lateinit var sensorDataTextView: TextView

    // PyTorch Mobile
    private var model: Module? = null
    private var modelFilePath: String? = null

    // 수집 버퍼
    private val dataCollectionBuffer = LinkedList<FloatArray>()
    private var isCollecting = false
    private var samplesSinceLastInference = 0

    // 메타
    private lateinit var scalerMean: FloatArray
    private lateinit var scalerStd: FloatArray
    private lateinit var classNames: Array<String>

    // 측정/로깅
    private lateinit var runDir: File
    private lateinit var inferenceLogFile: File
    private lateinit var predictionLogFile: File
    private lateinit var batteryLogFile: File
    private lateinit var pssLogFile: File
    private lateinit var systemInfoLogFile: File

    private val runId: String = System.currentTimeMillis().toString()
    private var runMode: RunMode = DEFAULT_RUN_MODE
    private var experimentDurationMs: Long = DEFAULT_EXPERIMENT_DURATION_MS

    private var warmupInferenceCount = 0
    private val warmupRuns = 30
    private var measuredInferenceCount = 0
    private var missedDeadlines = 0

    private var experimentFinished = false
    private var exportRequested = false
    private var lastPssLogElapsedMs = 0L

    private val resourceLogHandler = Handler(Looper.getMainLooper())
    private val stopHandler = Handler(Looper.getMainLooper())

    private val resourceLogRunnable = object : Runnable {
        override fun run() {
            appendBatteryLog()

            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastPssLogElapsedMs >= PSS_LOG_INTERVAL_MS) {
                appendPssLog()
                lastPssLogElapsedMs = nowElapsed
            }

            resourceLogHandler.postDelayed(this, BATTERY_LOG_INTERVAL_MS)
        }
    }

    private val stopRunnable = Runnable {
        finishExperimentAndRequestExport()
    }

    private val exportZipLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri == null) {
                Toast.makeText(
                    this,
                    "저장이 취소되었습니다. 로그는 앱 내부 저장소에 남아 있습니다.",
                    Toast.LENGTH_LONG
                ).show()
                finish()
                return@registerForActivityResult
            }

            try {
                exportLogsAsZip(uri)
                Toast.makeText(this, "로그 ZIP 저장 완료", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.e(TAG, "ZIP 저장 실패", e)
                Toast.makeText(this, "ZIP 저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_driving_test)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        runMode = parseRunMode(intent?.getStringExtra(EXTRA_RUN_MODE))
        experimentDurationMs =
            intent?.getLongExtra(EXTRA_DURATION_MS, DEFAULT_EXPERIMENT_DURATION_MS)
                ?: DEFAULT_EXPERIMENT_DURATION_MS

        resultTextView = findViewById(R.id.resultTextView)
        sensorDataTextView = findViewById(R.id.sensorDataTextView)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager

        if (runMode == RunMode.INFERENCE) {
            gyroscopeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

            if (gyroscopeSensor == null || accelerometerSensor == null) {
                Toast.makeText(this, "필요한 센서(자이로, 가속도)가 없습니다.", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
        }

        initLogFiles()

        if (runMode == RunMode.INFERENCE) {
            val modelLoadMs = loadModel()
            loadMetadata()
            appendSystemInfoLog(modelLoadMs = modelLoadMs, modelLoaded = model != null)
        } else {
            resultTextView.text = "IDLE mode\n배터리/PSS만 기록"
            sensorDataTextView.text = "센서/추론 비활성"
            appendSystemInfoLog(modelLoadMs = 0.0, modelLoaded = false)
        }

        Log.d(TAG, "Run mode = $runMode, durationMs = $experimentDurationMs, runId = $runId")
    }

    override fun onResume() {
        super.onResume()

        if (experimentFinished) return

        lastPssLogElapsedMs = 0L
        resourceLogHandler.post(resourceLogRunnable)
        stopHandler.postDelayed(stopRunnable, experimentDurationMs)

        if (runMode == RunMode.INFERENCE) {
            sensorManager.registerListener(this, gyroscopeSensor, SAMPLING_PERIOD_US)
            sensorManager.registerListener(this, accelerometerSensor, SAMPLING_PERIOD_US)
            startDataCollection()
        } else {
            isCollecting = false
            resultTextView.text = "IDLE mode\n배터리/PSS 측정 중...\n(60분 후 자동 종료)"
            sensorDataTextView.text = "센서/추론 비활성"
        }
    }

    override fun onPause() {
        super.onPause()

        sensorManager.unregisterListener(this)
        stopDataCollection()
        resourceLogHandler.removeCallbacks(resourceLogRunnable)

        if (!exportRequested) {
            stopHandler.removeCallbacks(stopRunnable)
        }
    }

    private fun parseRunMode(raw: String?): RunMode {
        return when (raw?.trim()?.uppercase(Locale.US)) {
            "IDLE" -> RunMode.IDLE
            "INFERENCE" -> RunMode.INFERENCE
            else -> DEFAULT_RUN_MODE
        }
    }

    private fun loadModel(): Double {
        return try {
            val loadStartNs = SystemClock.elapsedRealtimeNanos()
            modelFilePath = Utils.assetFilePath(this, "driver_classification.ptl")
            model = LiteModuleLoader.load(modelFilePath)
            val loadEndNs = SystemClock.elapsedRealtimeNanos()

            Log.d(TAG, "PyTorch 모델 로딩 성공")
            (loadEndNs - loadStartNs) / 1_000_000.0
        } catch (e: Exception) {
            Log.e(TAG, "모델 로딩 실패", e)
            -1.0
        }
    }

    private fun loadMetadata() {
        try {
            val scalerJson = readJsonAsset("meta/scaler.json")
            val meanArr = scalerJson.getJSONArray("mean")
            val scaleArr = scalerJson.getJSONArray("scale")

            require(meanArr.length() == N_FEATURES && scaleArr.length() == N_FEATURES) {
                "Scaler length mismatch with N_FEATURES=$N_FEATURES"
            }

            scalerMean = FloatArray(N_FEATURES) { i -> meanArr.getDouble(i).toFloat() }
            scalerStd = FloatArray(N_FEATURES) { i -> scaleArr.getDouble(i).toFloat() }

            val classesJson = readJsonAsset("meta/classes.json")
            val classesArr = classesJson.getJSONArray("classes")
            classNames = Array(classesArr.length()) { i -> classesArr.getString(i) }

            Log.d(TAG, "메타 로딩 성공: classes=${classNames.joinToString()}")
        } catch (e: Exception) {
            Log.e(TAG, "메타 로딩 실패. fallback 사용", e)

            classNames = arrayOf(
                "Hard Acceleration",
                "Sharp Right-Turn",
                "Hard Braking",
                "Sharp Left-Turn",
                "Right-Avoidance Maneuver",
                "Normal",
                "Left-Avoidance Maneuver"
            )

            scalerMean = floatArrayOf(
                38.441009572878215f,
                0.0007319219369152703f,
                0.0015709023628733539f,
                0.07144868358082178f,
                7.934497885272875f,
                1.4200370812632856f
            )
            scalerStd = floatArrayOf(
                94.3798123729175f,
                0.3829692795476584f,
                0.16983469547911526f,
                3.517027697909278f,
                3.5560124916708142f,
                4.855412966054435f
            )
        }
    }

    private fun startDataCollection() {
        if (isCollecting) return

        isCollecting = true
        dataCollectionBuffer.clear()
        samplesSinceLastInference = 0
        warmupInferenceCount = 0
        measuredInferenceCount = 0
        missedDeadlines = 0

        resultTextView.text = "INFERENCE mode\n데이터 수집 중... (${WINDOW_SEC}초)"
        Log.d(TAG, "데이터 수집 시작")
    }

    private fun stopDataCollection() {
        isCollecting = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isCollecting || runMode != RunMode.INFERENCE || experimentFinished) return

        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE ->
                System.arraycopy(event.values, 0, gyroscopeValues, 0, 3)

            Sensor.TYPE_ACCELEROMETER ->
                System.arraycopy(event.values, 0, accelerometerValues, 0, 3)
        }

        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val sample = floatArrayOf(
                gyroscopeValues[0], gyroscopeValues[1], gyroscopeValues[2],
                accelerometerValues[0], accelerometerValues[1], accelerometerValues[2]
            )

            dataCollectionBuffer.add(sample)

            while (dataCollectionBuffer.size > SAMPLES_PER_WIN) {
                dataCollectionBuffer.removeFirst()
            }

            val sensorText = "Acc: %.2f, %.2f, %.2f\nGyro: %.2f, %.2f, %.2f".format(
                Locale.US,
                accelerometerValues[0], accelerometerValues[1], accelerometerValues[2],
                gyroscopeValues[0], gyroscopeValues[1], gyroscopeValues[2]
            )
            sensorDataTextView.text = sensorText

            if (dataCollectionBuffer.size < SAMPLES_PER_WIN) {
                val percent =
                    (dataCollectionBuffer.size.toFloat() / SAMPLES_PER_WIN.toFloat() * 100).toInt()
                resultTextView.text = "INFERENCE mode\n초기 데이터 수집 ${percent}%"
                return
            }

            samplesSinceLastInference += 1

            if (samplesSinceLastInference >= SAMPLES_PER_STEP) {
                samplesSinceLastInference = 0
                performBatchInference()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun createSlidWin(
        data: List<FloatArray>,
        timeSteps: Int,
        stride: Int
    ): List<Array<FloatArray>> {
        val sequences = mutableListOf<Array<FloatArray>>()
        var i = 0
        while (i + timeSteps <= data.size) {
            sequences.add(data.subList(i, i + timeSteps).toTypedArray())
            i += stride
        }
        return sequences
    }

    private fun performBatchInference() {
        val m = model ?: run {
            resultTextView.text = "모델 로딩 실패"
            return
        }

        if (dataCollectionBuffer.size < TIME_STEPS) {
            resultTextView.text = "데이터 부족(${dataCollectionBuffer.size})"
            return
        }

        val t0 = SystemClock.elapsedRealtimeNanos()

        val tw0 = SystemClock.elapsedRealtimeNanos()
        val windows = createSlidWin(dataCollectionBuffer, TIME_STEPS, STRIDE)
        val tw1 = SystemClock.elapsedRealtimeNanos()

        if (windows.isEmpty()) {
            resultTextView.text = "윈도우 생성 실패"
            return
        }

        val tp0 = SystemClock.elapsedRealtimeNanos()

        val batch = windows.size
        val flat = FloatArray(batch * TIME_STEPS * N_FEATURES)

        var off = 0
        for (b in 0 until batch) {
            val win = windows[b]
            for (t in 0 until TIME_STEPS) {
                val f = win[t]
                for (j in 0 until N_FEATURES) {
                    val denom = if (scalerStd[j] != 0f) scalerStd[j] else 1f
                    flat[off] = (f[j] - scalerMean[j]) / denom
                    off += 1
                }
            }
        }

        val shape = longArrayOf(batch.toLong(), TIME_STEPS.toLong(), N_FEATURES.toLong())
        val inputTensor = Tensor.fromBlob(flat, shape)

        val tp1 = SystemClock.elapsedRealtimeNanos()

        val ti0 = SystemClock.elapsedRealtimeNanos()
        val out = m.forward(IValue.from(inputTensor)).toTensor()
        val ti1 = SystemClock.elapsedRealtimeNanos()

        val tt0 = SystemClock.elapsedRealtimeNanos()

        val logits = out.dataAsFloatArray
        val numClasses = logits.size / batch

        val avgProb = FloatArray(numClasses)
        for (b in 0 until batch) {
            val start = b * numClasses
            val probs = softmax(logits, start, numClasses)
            for (c in 0 until numClasses) {
                avgProb[c] += probs[c]
            }
        }
        for (c in 0 until numClasses) {
            avgProb[c] /= batch.toFloat()
        }

        val bestIdx = argmax(avgProb)
        val label = if (bestIdx in classNames.indices) classNames[bestIdx] else "UNKNOWN"
        val conf = avgProb[bestIdx]

        val probsPerClass = buildString {
            for (i in 0 until numClasses) {
                val name = if (i in classNames.indices) classNames[i] else "c$i"
                val p = avgProb[i] * 100f
                append("$name: ${String.format(Locale.US, "%.1f", p)}%\n")
            }
        }.trimEnd()

        val tt1 = SystemClock.elapsedRealtimeNanos()
        val t1 = SystemClock.elapsedRealtimeNanos()

        val tWindowMs = (tw1 - tw0) / 1_000_000.0
        val tPreprocessMs = (tp1 - tp0) / 1_000_000.0
        val tInferMs = (ti1 - ti0) / 1_000_000.0
        val tPostMs = (tt1 - tt0) / 1_000_000.0
        val tTotalMs = (t1 - t0) / 1_000_000.0

        val deadlineMiss = if (tTotalMs > 1000.0) 1 else 0
        if (deadlineMiss == 1) missedDeadlines++

        val phase = if (warmupInferenceCount < warmupRuns) {
            warmupInferenceCount++
            "warmup"
        } else {
            measuredInferenceCount++
            "measured"
        }

        appendInferenceLog(
            phase = phase,
            tWindowMs = tWindowMs,
            tPreprocessMs = tPreprocessMs,
            tInferMs = tInferMs,
            tPostMs = tPostMs,
            tTotalMs = tTotalMs,
            deadlineMiss = deadlineMiss,
            batchSize = batch
        )

        if (phase == "measured") {
            appendPredictionLog(
                label = label,
                confidence = conf,
                totalLatencyMs = tTotalMs
            )
        }

        Log.d(
            TAG,
            "[$phase] total=${String.format(Locale.US, "%.2f", tTotalMs)} ms, " +
                    "window=${String.format(Locale.US, "%.2f", tWindowMs)} ms, " +
                    "pre=${String.format(Locale.US, "%.2f", tPreprocessMs)} ms, " +
                    "infer=${String.format(Locale.US, "%.2f", tInferMs)} ms, " +
                    "post=${String.format(Locale.US, "%.2f", tPostMs)} ms, " +
                    "label=$label, conf=${String.format(Locale.US, "%.2f", conf)}, miss=$missedDeadlines"
        )

        runOnUiThread {
            val topLine = "Prediction: $label (${(conf * 100).toInt()}%)"
            val statusLine =
                "Latency: ${String.format(Locale.US, "%.1f", tTotalMs)} ms | Warmup: $warmupInferenceCount/$warmupRuns | Missed: $missedDeadlines"
            resultTextView.text = "$topLine\n$statusLine\n\n$probsPerClass"
        }
    }

    private fun softmax(src: FloatArray, start: Int, len: Int): FloatArray {
        var maxLogit = src[start]
        for (i in 1 until len) maxLogit = max(maxLogit, src[start + i])

        val exps = FloatArray(len)
        var sum = 0.0
        for (i in 0 until len) {
            val v = exp((src[start + i] - maxLogit).toDouble())
            exps[i] = v.toFloat()
            sum += v
        }

        if (sum == 0.0) return FloatArray(len) { 1f / len }

        val out = FloatArray(len)
        for (i in 0 until len) out[i] = (exps[i] / sum).toFloat()
        return out
    }

    private fun argmax(a: FloatArray): Int {
        var bi = 0
        var bv = a[0]
        for (i in 1 until a.size) {
            if (a[i] > bv) {
                bv = a[i]
                bi = i
            }
        }
        return bi
    }

    private fun readJsonAsset(path: String): JSONObject {
        assets.open(path).use { ins ->
            val reader = BufferedReader(InputStreamReader(ins))
            val sb = StringBuilder()
            var line: String? = reader.readLine()
            while (line != null) {
                sb.append(line)
                line = reader.readLine()
            }
            return JSONObject(sb.toString())
        }
    }

    private fun initLogFiles() {
        runDir = File(filesDir, "battery_run_${runMode.name.lowercase(Locale.US)}_$runId")
        if (!runDir.exists()) runDir.mkdirs()

        inferenceLogFile = File(runDir, "inference_latency_log.csv")
        predictionLogFile = File(runDir, "prediction_log.csv")
        batteryLogFile = File(runDir, "battery_log.csv")
        pssLogFile = File(runDir, "pss_log.csv")
        systemInfoLogFile = File(runDir, "system_info_log.csv")

        if (!inferenceLogFile.exists()) {
            inferenceLogFile.appendText(
                "runId,timestampMs,mode,phase,tWindowMs,tPreprocessMs,tInferMs,tPostMs,tTotalMs,deadlineMiss,batchSize,warmupCount,measuredCount\n"
            )
        }

        if (!predictionLogFile.exists()) {
            predictionLogFile.appendText(
                "runId,timestampMs,mode,predLabel,confidence,totalLatencyMs,measuredInferenceCount,missedDeadlines\n"
            )
        }

        if (!batteryLogFile.exists()) {
            batteryLogFile.appendText(
                "runId,timestampMs,mode,batteryPct,isCharging,plugType,currentNowUa,currentNowMa,currentAvgUa,currentAvgMa,chargeCounterUah,chargeCounterMah,energyCounterNwh,energyCounterMwh\n"
            )
        }

        if (!pssLogFile.exists()) {
            pssLogFile.appendText("runId,timestampMs,mode,pssMb\n")
        }

        if (!systemInfoLogFile.exists()) {
            systemInfoLogFile.appendText(
                "runId,timestampMs,mode,modelLoaded,modelPath,modelSizeMb,modelLoadMs,warmupRuns,fs,windowSec,stepSec,timeSteps,stride,nFeatures,batteryLogIntervalMs,pssLogIntervalMs,experimentDurationMs\n"
            )
        }
    }

    private fun appendSystemInfoLog(modelLoadMs: Double, modelLoaded: Boolean) {
        val ts = System.currentTimeMillis()
        val modelPath = modelFilePath ?: ""
        val modelSizeMb = try {
            if (!modelFilePath.isNullOrEmpty()) {
                File(modelFilePath!!).length() / (1024.0 * 1024.0)
            } else {
                -1.0
            }
        } catch (e: Exception) {
            -1.0
        }

        systemInfoLogFile.appendText(
            buildString {
                append(runId).append(',')
                append(ts).append(',')
                append(runMode.name).append(',')
                append(if (modelLoaded) 1 else 0).append(',')
                append(modelPath).append(',')
                append(fmt(modelSizeMb)).append(',')
                append(fmt(modelLoadMs)).append(',')
                append(warmupRuns).append(',')
                append(FS).append(',')
                append(WINDOW_SEC).append(',')
                append(STEP_SEC).append(',')
                append(TIME_STEPS).append(',')
                append(STRIDE).append(',')
                append(N_FEATURES).append(',')
                append(BATTERY_LOG_INTERVAL_MS).append(',')
                append(PSS_LOG_INTERVAL_MS).append(',')
                append(experimentDurationMs).append('\n')
            }
        )
    }

    private fun appendInferenceLog(
        phase: String,
        tWindowMs: Double,
        tPreprocessMs: Double,
        tInferMs: Double,
        tPostMs: Double,
        tTotalMs: Double,
        deadlineMiss: Int,
        batchSize: Int
    ) {
        val ts = System.currentTimeMillis()
        inferenceLogFile.appendText(
            buildString {
                append(runId).append(',')
                append(ts).append(',')
                append(runMode.name).append(',')
                append(phase).append(',')
                append(fmt(tWindowMs)).append(',')
                append(fmt(tPreprocessMs)).append(',')
                append(fmt(tInferMs)).append(',')
                append(fmt(tPostMs)).append(',')
                append(fmt(tTotalMs)).append(',')
                append(deadlineMiss).append(',')
                append(batchSize).append(',')
                append(warmupInferenceCount).append(',')
                append(measuredInferenceCount).append('\n')
            }
        )
    }

    private fun appendPredictionLog(
        label: String,
        confidence: Float,
        totalLatencyMs: Double
    ) {
        val ts = System.currentTimeMillis()
        predictionLogFile.appendText(
            buildString {
                append(runId).append(',')
                append(ts).append(',')
                append(runMode.name).append(',')
                append(label).append(',')
                append(fmt(confidence.toDouble())).append(',')
                append(fmt(totalLatencyMs)).append(',')
                append(measuredInferenceCount).append(',')
                append(missedDeadlines).append('\n')
            }
        )
    }

    private fun getBatteryManager(): BatteryManager {
        return getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    }

    private fun getBatteryIntPropertyOrNull(id: Int): Int? {
        val value = getBatteryManager().getIntProperty(id)
        return if (value == Int.MIN_VALUE) null else value
    }

    private fun getBatteryLongPropertyOrNull(id: Int): Long? {
        val value = getBatteryManager().getLongProperty(id)
        return if (value == Long.MIN_VALUE) null else value
    }

    private fun readBatterySnapshot(): BatterySnapshot {
        val batteryStatus: Intent? =
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) {
            level * 100.0 / scale.toDouble()
        } else {
            null
        }

        val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging =
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL

        val plugType = batteryStatus?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1

        return BatterySnapshot(
            batteryPct = batteryPct,
            isCharging = isCharging,
            plugType = plugType,
            currentNowUa = getBatteryIntPropertyOrNull(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            currentAvgUa = getBatteryIntPropertyOrNull(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            chargeCounterUah = getBatteryIntPropertyOrNull(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            energyCounterNwh = getBatteryLongPropertyOrNull(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
        )
    }

    private fun appendBatteryLog() {
        val ts = System.currentTimeMillis()
        val s = readBatterySnapshot()

        val currentNowMa = uaToMa(s.currentNowUa)
        val currentAvgMa = uaToMa(s.currentAvgUa)
        val chargeCounterMah = uahToMah(s.chargeCounterUah)
        val energyCounterMwh = nwhToMwh(s.energyCounterNwh)

        batteryLogFile.appendText(
            buildString {
                append(runId).append(',')
                append(ts).append(',')
                append(runMode.name).append(',')
                append(fmt(s.batteryPct)).append(',')
                append(if (s.isCharging) 1 else 0).append(',')
                append(s.plugType).append(',')
                append(csvOrBlank(s.currentNowUa)).append(',')
                append(fmt(currentNowMa)).append(',')
                append(csvOrBlank(s.currentAvgUa)).append(',')
                append(fmt(currentAvgMa)).append(',')
                append(csvOrBlank(s.chargeCounterUah)).append(',')
                append(fmt(chargeCounterMah)).append(',')
                append(csvOrBlank(s.energyCounterNwh)).append(',')
                append(fmt(energyCounterMwh)).append('\n')
            }
        )
    }

    private fun getAppPssMb(): Double {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val pid = android.os.Process.myPid()
        val memInfo: Debug.MemoryInfo = am.getProcessMemoryInfo(intArrayOf(pid))[0]
        return memInfo.totalPss / 1024.0
    }

    private fun appendPssLog() {
        val ts = System.currentTimeMillis()
        val pssMb = getAppPssMb()
        pssLogFile.appendText("$runId,$ts,${runMode.name},${fmt(pssMb)}\n")
    }

    private fun finishExperimentAndRequestExport() {
        if (experimentFinished) return
        experimentFinished = true
        exportRequested = true

        sensorManager.unregisterListener(this)
        stopDataCollection()
        resourceLogHandler.removeCallbacks(resourceLogRunnable)
        stopHandler.removeCallbacks(stopRunnable)

        appendBatteryLog()
        appendPssLog()

        resultTextView.text = "실험 종료\n로그 저장 위치를 선택하세요."
        sensorDataTextView.text = "ZIP 내보내기 준비 중..."

        val zipName = "driver_imu_${runMode.name.lowercase(Locale.US)}_$runId.zip"
        exportZipLauncher.launch(zipName)
    }

    private fun exportLogsAsZip(uri: android.net.Uri) {
        contentResolver.openOutputStream(uri)?.use { output ->
            ZipOutputStream(output).use { zos ->
                val files = runDir.listFiles()?.sortedBy { it.name } ?: emptyList()
                for (file in files) {
                    if (!file.isFile) continue

                    FileInputStream(file).use { fis ->
                        zos.putNextEntry(ZipEntry(file.name))
                        fis.copyTo(zos)
                        zos.closeEntry()
                    }
                }
            }
        } ?: throw IllegalStateException("OutputStream을 열 수 없습니다.")
    }

    private fun uaToMa(v: Int?): Double? = v?.toDouble()?.div(1000.0)
    private fun uahToMah(v: Int?): Double? = v?.toDouble()?.div(1000.0)
    private fun nwhToMwh(v: Long?): Double? = v?.toDouble()?.div(1_000_000.0)
    private fun csvOrBlank(v: Any?): String = v?.toString() ?: ""

    private fun fmt(v: Double?): String {
        return if (v == null || v.isNaN() || v.isInfinite()) {
            ""
        } else {
            String.format(Locale.US, "%.6f", v)
        }
    }

    companion object {
        const val EXTRA_RUN_MODE = "run_mode"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val DEFAULT_EXPERIMENT_DURATION_MS = 60 * 60 * 1000L

        private val DEFAULT_RUN_MODE = RunMode.INFERENCE

        private const val TIME_STEPS = 128
        private const val STRIDE = 32
        private const val N_FEATURES = 6

        private const val FS = 100
        private const val WINDOW_SEC = 5
        private const val STEP_SEC = 1
        private const val SAMPLES_PER_WIN = WINDOW_SEC * FS
        private const val SAMPLES_PER_STEP = STEP_SEC * FS

        private const val SAMPLING_PERIOD_US: Int = 10000

        private const val BATTERY_LOG_INTERVAL_MS = 1000L
        private const val PSS_LOG_INTERVAL_MS = 5000L
    }
}