package com.example.driver_imu

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

object Utils {
    /**
     * assets 폴더의 파일을 앱 내부 캐시 디렉토리로 복사하고,
     * 해당 파일의 절대 경로를 반환합니다.
     */
    @Throws(IOException::class)
    fun assetFilePath(context: Context, assetName: String): String? {
        val file = File(context.cacheDir, assetName)
        if (file.exists() && file.length() > 0) {
            return file.absolutePath
        }

        try {
            context.assets.open(assetName).use { inputStream ->
                FileOutputStream(file).use { outputStream ->
                    val buffer = ByteArray(4 * 1024)
                    var read: Int
                    while (inputStream.read(buffer).also { read = it } != -1) {
                        outputStream.write(buffer, 0, read)
                    }
                    outputStream.flush()
                }
                return file.absolutePath
            }
        } catch (e: IOException) {
            Log.e("Utils", "Error process asset $assetName to file path")
        }
        return null
    }
}