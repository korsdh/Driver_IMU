package com.example.driver_imu

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.renderscript.Sampler
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.pytorch.IValue
import org.pytorch.LiteModuleLoader
import org.pytorch.Module
import org.pytorch.Tensor
import java.util.*

class DrivingTestActivity: AppCompatActivity(), SensorEventListener {
    private val TAG = "DrivingTestActivity"

    // 센서 관리
    private lateinit var sensorManager: SensorManager
    private var gyroscopeSensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private val gyroscopeValues = FloatArray(3)
    private val accelerometerValues = FloatArray(3)

    // UI 관리
    private lateinit var resultTextView: TextView
    private lateinit var sensorDataTextView: TextView

    // pytorch 모델
    private var model: Module? = null
    // 실시간 센서 데이터를 담을 buffer
    private val sensorBuffer: LinkedList<FloatArray> = LinkedList()
    private val probabilityBuffer = LinkedList<FloatArray>()

    override fun onCreate(savedInstanceState: Bundle?){
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_driving_test)

        // initiate Sensor manager
        resultTextView = findViewById(R.id.resultTextView)
        sensorDataTextView = findViewById(R.id.sensorDataTextView)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        gyroscopeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (gyroscopeSensor == null || accelerometerSensor == null){
            Toast.makeText(this, "There is on sensor(gyro, accel)", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // pytorch 모델 로드
        try{
            val modelPath = Utils.assetFilePath(this, "driver_classification.ptl")
            model = LiteModuleLoader.load(modelPath)
            Log.d(TAG, "PyTorch 모델 로딩 성공!")
        } catch(e: Exception){
            Log.e(TAG, "모델 로딩 실패 $e")
            Toast.makeText(this, "failed to load model", Toast.LENGTH_SHORT).show()
        }
    }
    override fun onResume(){
        super.onResume()
        gyroscopeSensor?.also { sensorManager.registerListener(this, it, SAMPLING_PERIOD_US) }
        accelerometerSensor?.also{ sensorManager.registerListener(this, it, SAMPLING_PERIOD_US)}
    }

    override fun onPause(){
        super.onPause()
        // 배터리 절약을 위해 listener 해제
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> System.arraycopy(event.values, 0, gyroscopeValues, 0, 3)
            Sensor.TYPE_ACCELEROMETER -> System.arraycopy(
                event.values,
                0,
                accelerometerValues,
                0,
                3
            )
        }

        // 가속도 센서값이 업데이트될 때마다 로직 실행 (중복 실행 방지)
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            // 모델 입력에 필요한 6개 피처만 사용
            val currentFeatures = floatArrayOf(
                gyroscopeValues[0], gyroscopeValues[1], gyroscopeValues[2],
                accelerometerValues[0], accelerometerValues[1], accelerometerValues[2]
            )

            // UI에 현재 센서 값 표시 (디버깅용)
            val sensorText = "Acc: %.2f, %.2f, %.2f\nGyro: %.2f, %.2f, %.2f".format(
                accelerometerValues[0], accelerometerValues[1], accelerometerValues[2],
                gyroscopeValues[0], gyroscopeValues[1], gyroscopeValues[2]
            )
            sensorDataTextView.text = sensorText

            // 버퍼에 데이터 추가 및 관리
            sensorBuffer.add(currentFeatures)
            if (sensorBuffer.size > TIME_STEPS) {
                sensorBuffer.removeFirst()
            }

            // 버퍼가 다 차면 추론 실행
            if(sensorBuffer.size == TIME_STEPS){
                performInference()
            }
        }
    }

    override fun onAccuracyChanged(p0: Sensor?, p1: Int) {

    }

    private fun softmax(logits: FloatArray): FloatArray{
        val maxLogit = logits.maxOrNull() ?: 0.0f
        val exps = logits.map {kotlin.math.exp(it - maxLogit)}
        val sumExps = exps.sum()

        if (sumExps == 0f){
            return FloatArray(logits.size){1.0f/logits.size}
        }

        return exps.map {it / sumExps}.toFloatArray()
    }

    private fun performInference(){
        if (model == null) return

        val windowData = sensorBuffer.toTypedArray()
        val scaledData = FloatArray(TIME_STEPS * N_FEATURES)
        for (i in 0 until TIME_STEPS){
            for (j in 0 until N_FEATURES){
                scaledData[i * N_FEATURES + j] = (windowData[i][j] - SCALER_MEAN[j]) / SCALER_STD[j]
            }
        }
        val shape = longArrayOf(1, TIME_STEPS.toLong(), N_FEATURES.toLong())
        val inputTensor = Tensor.fromBlob(scaledData, shape)

        // 단일 윈도우에 대한 확률 계산
        val outputTensor = model!!.forward(IValue.from(inputTensor)).toTensor()
        val logits = outputTensor.dataAsFloatArray
        val Probabilities = softmax(logits)

        probabilityBuffer.add(Probabilities)
        // 확률 버퍼에 최신 확률 추가 및 관리
        if(probabilityBuffer.size > PROBABILITY_BUFFER_SIZE){
            probabilityBuffer.removeFirst()
        }

        if(probabilityBuffer.size < PROBABILITY_BUFFER_SIZE){
            runOnUiThread{ resultTextView.text = "분석중..."}
            return
        }

        val avgProbabilities = FloatArray(N_CLASSES) // 버퍼에 있는 모든 확률들을 평균낸다 (Soft Voting)
        for (probs in probabilityBuffer){
            for (i in probs.indices){
                avgProbabilities[i] += probs[i]
            }
        }
        for(i in avgProbabilities.indices){
            avgProbabilities[i] /= PROBABILITY_BUFFER_SIZE.toFloat()
        }

        val maxScoreIdx = avgProbabilities.indices.maxByOrNull { avgProbabilities[it] } ?: -1
        val confidence = if(maxScoreIdx != -1) avgProbabilities[maxScoreIdx] else 0.0f

        // Confidence threshold 적용
        val threshold = 0.80f
        val finalPrediction = if (confidence >= threshold){
            CLASS_NAMES[maxScoreIdx]
        } else{
            "정상"
        }

        // UI 업데이트
        val resultText = "$finalPrediction (신뢰도: ${"%.1f".format(confidence * 100)}%"
        Log.d(TAG, "추론 결과: $resultText")
        runOnUiThread{
            resultTextView.text = resultText
        }
    }

    companion object {
        private const val TIME_STEPS = 100
        private const val N_FEATURES = 6
        private const val N_CLASSES = 5
        private const val SAMPLING_PERIOD_US: Int = 50000

        private const val PROBABILITY_BUFFER_SIZE = 15 // 최근 5개 윈도우의 예측을 평균낸다.
        // !! 매우 중요 !! - Python 학습 코드의 StandardScaler 값과 동일해야 함
        // 이 값들은 Python 코드에서 scaler.mean_ 과 scaler.scale_ 을 출력하여 알아낸 뒤,
        // 여기에 정확하게 복사해 넣어야 합니다.
        private val SCALER_MEAN = floatArrayOf(
            -0.000193831200f, 0.00745435850f, 0.0223011128f,  // gyro_x, y, z 평균
            0.0348874062f, 6.81952375f, 4.90091115f         // acc_x, y, z 평균
        )
        private val SCALER_STD = floatArrayOf(
            0.28170101f, 0.33465226f, 0.29288824f,   // gyro_x, y, z 표준편차
            2.53196474f, 3.46464365f, 5.30368587f    // acc_x, y, z 표준편차
        )
        private val CLASS_NAMES = arrayOf("급가속", "급정지", "급우회전", "급좌회전", "정상")
    }


}