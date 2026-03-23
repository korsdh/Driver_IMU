package com.example.driver_imu

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import org.pytorch.LiteModuleLoader
import androidx.appcompat.app.AppCompatActivity

class LabelSelectionActivity : AppCompatActivity() {
    private lateinit var categoryGroup: RadioGroup
    private lateinit var labelGroup: RadioGroup
    private lateinit var startButton: Button
    private lateinit var drivingTestButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate")
        try{
            System.loadLibrary("pytorch_jni_lite")
            Log.d(TAG, "PyTorch jni lite 라이브러리 로딩 성공")
        } catch (e: UnsatisfiedLinkError){
            Log.e(TAG, "PyTorch jni lite 라이브러리 로딩 실패", e)
        }

        setContentView(R.layout.activity_label_selection)

        categoryGroup = findViewById(R.id.categoryGroup)
        labelGroup = findViewById(R.id.labelGroup)
        startButton = findViewById(R.id.startButton)
        drivingTestButton = findViewById(R.id.drivingTest)

        categoryGroup.setOnCheckedChangeListener { _, checkedId ->
            labelGroup.removeAllViews()
            val labels = if (checkedId == R.id.radioAbnormal) {
                Log.d(TAG, "Category: 이상")
                arrayOf("급가속", "급정지", "급좌회전", "급우회전", "우회피기동", "좌회피기동")
            } else {
                Log.d(TAG, "Category: 정상")
                arrayOf("정상 가속", "정상 감속", "정상 좌회전", "정상 우회전")
            }
            labels.forEach { text ->
                val rb = RadioButton(this)
                rb.text = text
                labelGroup.addView(rb)
            }
        }

        startButton.setOnClickListener {
            Log.d(TAG, "Start button clicked")
            if (categoryGroup.checkedRadioButtonId == -1 || labelGroup.checkedRadioButtonId == -1) {
                Toast.makeText(this, "레이블을 선택하세요.", Toast.LENGTH_SHORT).show()
                Log.w(TAG, "Label not selected")
                return@setOnClickListener
            }
            val selected = findViewById<RadioButton>(labelGroup.checkedRadioButtonId)
            val intent = Intent(this, MainActivity::class.java)
            intent.putExtra("selected_label", selected.text.toString())
            val category = if (categoryGroup.checkedRadioButtonId == R.id.radioAbnormal) {
                "이상"
            } else {
                "정상"
            }
            Log.d(TAG, "Selected: category=$category, label=${selected.text}")
            intent.putExtra("selected_category", category)
            startActivity(intent)
        }

        drivingTestButton.setOnClickListener {
            val intent = Intent(this, DrivingTestActivity::class.java)
            startActivity(intent)
        }
    }

    companion object {
        private const val TAG = "LabelSelection"
    }
}