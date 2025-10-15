package com.example.driver_imu

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.pytorch.IValue
import org.pytorch.LiteModuleLoader
import org.pytorch.Module
import org.pytorch.Tensor
import java.util.*

class DrivingTestActivity : AppCompatActivity(), SensorEventListener {

    private val TAG = "DrivingTestActivity"

    // 센서 관리
    private lateinit var sensorManager: SensorManager
    private var gyroscopeSensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private val gyroscopeValues = FloatArray(3)
    private val accelerometerValues = FloatArray(3)

    // UI 요소
    private lateinit var resultTextView: TextView
    private lateinit var sensorDataTextView: TextView

    // PyTorch 모델
    private var model: Module? = null
    // 10초간 센서 데이터를 수집할 버퍼
    private val dataCollectionBuffer = LinkedList<FloatArray>()
    private var isCollecting = false
    private var countDownTimer: CountDownTimer? = null

    private val handler = Handler(Looper.getMainLooper())
    private var restartRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_driving_test)

        resultTextView = findViewById(R.id.resultTextView)
        sensorDataTextView = findViewById(R.id.sensorDataTextView)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        gyroscopeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (gyroscopeSensor == null || accelerometerSensor == null) {
            Toast.makeText(this, "필요한 센서(자이로, 가속도)가 없습니다.", Toast.LENGTH_SHORT).show()
            finish(); return
        }

        try {
            val modelPath = Utils.assetFilePath(this, "driver_classification.ptl")
            model = LiteModuleLoader.load(modelPath)
            Log.d(TAG, "PyTorch 모델 로딩 성공!")
        } catch (e: Exception) {
            Log.e(TAG, "모델 로딩 실패", e)
        }
    }

    // [수정] 액티비티가 화면에 보이면 자동으로 데이터 수집 사이클 시작
    override fun onResume() {
        super.onResume()
        sensorManager.registerListener(this, gyroscopeSensor, SAMPLING_PERIOD_US)
        sensorManager.registerListener(this, accelerometerSensor, SAMPLING_PERIOD_US)
        // 첫 분석 사이클 시작
        startDataCollection()
    }

    // [수정] 액티비티가 화면에서 사라지면 센서와 타이머 모두 중지
    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        stopDataCollection()
    }

    private fun startDataCollection() {
        if (isCollecting) return // 이미 수집 중이면 중복 실행 방지

        isCollecting = true
        dataCollectionBuffer.clear()
        Log.d(TAG, "10초 데이터 수집 시작.")

        countDownTimer = object : CountDownTimer(4000, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                resultTextView.text = "데이터 수집 중... (${millisUntilFinished / 1000}초)"
            }

            override fun onFinish() {
                Log.d(TAG, "10초 데이터 수집 완료. 추론 시작.")
                // [수정] 추론 중에는 데이터 수집을 멈춤
                isCollecting = false
                performBatchInference()
            }
        }.start()
    }

    private fun stopDataCollection() {
        countDownTimer?.cancel()
        restartRunnable?.let { handler.removeCallbacks(it)}
        isCollecting = false
        Log.d(TAG, "데이터 수집 중지.")
    }

    override fun onSensorChanged(event: SensorEvent) {
        // 데이터 수집 상태일 때만 버퍼에 데이터 추가
        if (!isCollecting) return

        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> System.arraycopy(event.values, 0, gyroscopeValues, 0, 3)
            Sensor.TYPE_ACCELEROMETER -> System.arraycopy(event.values, 0, accelerometerValues, 0, 3)
        }

        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val currentFeatures = floatArrayOf(
                gyroscopeValues[0], gyroscopeValues[1], gyroscopeValues[2],
                accelerometerValues[0], accelerometerValues[1], accelerometerValues[2]
            )
            dataCollectionBuffer.add(currentFeatures)

            val sensorText = "Acc: %.2f, %.2f, %.2f\nGyro: %.2f, %.2f, %.2f".format(
                accelerometerValues[0], accelerometerValues[1], accelerometerValues[2],
                gyroscopeValues[0], gyroscopeValues[1], gyroscopeValues[2]
            )
            sensorDataTextView.text = sensorText
        }
    }

    private fun createSlidWin(data: List<FloatArray>, timeSteps: Int, stride: Int): List<Array<FloatArray>> {
        val sequences = mutableListOf<Array<FloatArray>>()
        for (i in 0 until data.size - timeSteps + 1 step stride) {
            sequences.add(data.subList(i, i + timeSteps).toTypedArray())
        }
        return sequences
    }

    private fun performBatchInference() {
        if (model == null) {
            resultTextView.text = "모델 로딩 실패"; return
        }
        if (dataCollectionBuffer.size < TIME_STEPS) {
            resultTextView.text = "데이터 부족(${dataCollectionBuffer.size})";
            // 데이터가 부족해도 다음 사이클을 다시 시작
            startDataCollection()
            return
        }

        resultTextView.text = "추론 중..."

        // --- 추론 로직 (이전과 동일) ---
        val allWindows = createSlidWin(dataCollectionBuffer, TIME_STEPS, STRIDE)
        if (allWindows.isEmpty()){
            resultTextView.text = "윈도우 생성 실패";
            startDataCollection(); return
        }

        val batchSize = allWindows.size
        val flatScaledData = FloatArray(batchSize * TIME_STEPS * N_FEATURES)
        // ... (스케일링 및 텐서 변환 로직은 길어서 생략, 이전 코드와 동일) ...
        for (winIdx in 0 until batchSize) {
            val window = allWindows[winIdx]
            for (i in 0 until TIME_STEPS) {
                for (j in 0 until N_FEATURES) {
                    val offset = winIdx * TIME_STEPS * N_FEATURES + i * N_FEATURES + j
                    flatScaledData[offset] = (window[i][j] - SCALER_MEAN[j]) / SCALER_STD[j]
                }
            }
        }

        val shape = longArrayOf(batchSize.toLong(), TIME_STEPS.toLong(), N_FEATURES.toLong())
        val inputTensor = Tensor.fromBlob(flatScaledData, shape)

        val outputTensor = model!!.forward(IValue.from(inputTensor)).toTensor()
        val logitsBatch = outputTensor.dataAsFloatArray

        val numClasses = logitsBatch.size / batchSize
        val avgProbabilities = FloatArray(numClasses)
        for(i in 0 until batchSize) {
            val singleLogits = logitsBatch.sliceArray(i * numClasses until (i + 1) * numClasses)
            val singleProbs = softmax(singleLogits)
            for (j in singleProbs.indices) {
                avgProbabilities[j] += singleProbs[j]
            }
        }
        for (i in avgProbabilities.indices) {
            avgProbabilities[i] /= batchSize.toFloat()
        }

        val maxScoreIdx = avgProbabilities.indices.maxByOrNull { avgProbabilities[it] } ?: -1
        val confidence = if(maxScoreIdx != -1) avgProbabilities[maxScoreIdx] else 0.0f

        val confidenceThreshold = 0.30f
//        val finalPrediction = if (confidence >= confidenceThreshold) CLASS_NAMES[maxScoreIdx] else "정상"
        val finalPrediction = CLASS_NAMES[maxScoreIdx]
//        val resultText = "$finalPrediction (신뢰도: ${"%.1f".format(confidence * 100)}%)"
        val resultText = "$finalPrediction"
        Log.d(TAG, "10초 분석 결과: $resultText, $confidence")

        runOnUiThread {
            resultTextView.text = resultText
        }

        // VVVV [수정] 추론이 끝나면 바로 시작하는 대신 3초 지연 후 다음 사이클 시작 VVVV
        restartCycleAfterDelay()
    }

    private fun softmax(logits: FloatArray): FloatArray {
        // ... (softmax 함수는 이전과 동일)
        val maxLogit = logits.maxOrNull() ?: 0.0f
        val exps = logits.map { kotlin.math.exp(it - maxLogit) }
        val sumExps = exps.sum()
        if (sumExps == 0f) return FloatArray(logits.size) { 1.0f / logits.size }
        return exps.map { it / sumExps }.toFloatArray()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun restartCycleAfterDelay(){
        runOnUiThread{
            val currentText = resultTextView.text.toString().split("\n")[0]
            resultTextView.text = "$currentText\n"
        }

        restartRunnable = Runnable{ startDataCollection() }
        restartRunnable?.let { handler.postDelayed(it, 3000) }
    }

    companion object {
        private const val TIME_STEPS = 128
        private const val STRIDE = 64
        private const val N_FEATURES = 6
        private const val SAMPLING_PERIOD_US: Int = 20000 // 50Hz

        private val CLASS_NAMES = arrayOf("급가속", "급정지", "급우회전", "급좌회전", "정상") // "정상" 제외
        // ... (SCALER_MEAN, SCALER_STD는 이전과 동일)
        private val SCALER_MEAN = floatArrayOf(-0.000193831200f, 0.00745435850f, 0.0223011128f, 0.0348874062f, 6.81952375f, 4.90091115f)
        private val SCALER_STD = floatArrayOf(0.28170101f, 0.33465226f, 0.29288824f, 2.53196474f, 3.46464365f, 5.30368587f)
    }
}