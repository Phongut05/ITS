package com.intelligenttraffic.alertdrive

import android.content.Context
import android.graphics.*
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import android.graphics.PointF
import com.google.mlkit.vision.face.FaceContour
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Simple Real-Time Drowsiness Detection System
 * Chỉ giữ lại những thứ thực sự cần thiết
 */
class DrowsinessDetector(
    private val context: Context,
    private val onStateChanged: (DrowsinessState) -> Unit,
    private val onOverlayUpdate: (Bitmap?) -> Unit,
    private val onFrameUpdate: (Bitmap) -> Unit
) : ImageAnalysis.Analyzer {

    companion object {
        private const val EAR_THRESHOLD = 0.22f
        private const val CONSECUTIVE_FRAMES = 5  // Tránh cảnh báo nhah khi chớp mắt
    }

    private var frameSkipCounter = 0
    private var currentState = DrowsinessState()
    private var consecutiveClosedCount = 0
    private var totalFrameCount = 0

    // Simple face detector
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            // 1. Phải dùng ACCURATE để điểm mắt đứng yên, không bị rung lắc sai số
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)

            // 2. BẮT BUỘC PHẢI CÓ dòng này mới lấy được điểm p1, p2... để tính công thức
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)

            // 3. Hỗ trợ thêm
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)

            // 4. Giữ nguyên setting kích thước của bạn
            .setMinFaceSize(0.15f)
            .enableTracking()
            .build()
    )

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        // Process every 3 frames for better performance
        frameSkipCounter++
        if (frameSkipCounter % 3 != 0) {
            imageProxy.close()
            return
        }

        val bitmap = imageProxyToBitmap(imageProxy)
        if (bitmap == null) {
            imageProxy.close()
            return
        }

        onFrameUpdate(bitmap)

        val mediaImage = imageProxy.image
        if (mediaImage != null) {
            val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)

            detector.process(inputImage)
                .addOnSuccessListener { faces ->
                    processFaces(faces, bitmap)
                }
                .addOnFailureListener {
                    handleNoFace(bitmap)
                }
                .addOnCompleteListener {
                    imageProxy.close()
                }
        } else {
            imageProxy.close()
        }
    }

    private fun processFaces(faces: List<Face>, bitmap: Bitmap) {
        totalFrameCount++

        if (faces.isEmpty()) {
            handleNoFace(bitmap)
            return
        }

        // Take the first face (simplest approach)
        val face = faces[0]

        // Calculate EAR from eye open probability (most reliable)
        val ear = calculateEAR(face)

        // Check if eyes are closed
        val isEyesClosed = ear < EAR_THRESHOLD

        if (isEyesClosed) {
            consecutiveClosedCount++
        } else {
            consecutiveClosedCount = 0
        }

        // Determine alert level
        val alertLevel = when {
            consecutiveClosedCount >= CONSECUTIVE_FRAMES -> AlertLevel.CRITICAL
            consecutiveClosedCount >= 2 -> AlertLevel.WARNING
            else -> AlertLevel.NORMAL
        }

        // Update state
        currentState = currentState.copy(
            faceDetected = true,
            eyeAspectRatio = ear,
            consecutiveClosedFrames = consecutiveClosedCount,
            alertLevel = alertLevel
        )

        onStateChanged(currentState)
        drawOverlay(bitmap, face, alertLevel)

        // Simple logging
        if (totalFrameCount % 15 == 0) {
            Log.d("DrowsinessDetector", "EAR: %.3f | Closed: %d/%d | Alert: %s"
                .format(ear, consecutiveClosedCount, CONSECUTIVE_FRAMES, alertLevel))
        }
    }

    // Hàm tính khoảng cách Euclidean giữa 2 điểm
    private fun euclideanDistance(p1: PointF, p2: PointF): Float {
        val xDiff = p1.x - p2.x
        val yDiff = p1.y - p2.y
        return sqrt(xDiff.pow(2) + yDiff.pow(2))
    }

    private fun calculateEAR(face: Face): Float {
        // Lấy danh sách điểm viền mắt trái và phải
        val leftEyeContour = face.getContour(FaceContour.LEFT_EYE)?.points
        val rightEyeContour = face.getContour(FaceContour.RIGHT_EYE)?.points

        if (leftEyeContour.isNullOrEmpty() || rightEyeContour.isNullOrEmpty()) {
            // Nếu không tìm thấy viền mắt (do xa quá hoặc che mặt), trả về giá trị an toàn
            return 0.3f
        }

        // Tính EAR cho từng mắt
        val leftEAR = getEyeAspectRatio(leftEyeContour)
        val rightEAR = getEyeAspectRatio(rightEyeContour)

        // Trả về trung bình cộng của 2 mắt để tăng độ chính xác
        return (leftEAR + rightEAR) / 2.0f
    }

    // Hàm áp dụng công thức trong ảnh
    private fun getEyeAspectRatio(points: List<PointF>): Float {

        //  1  2  3  4  5  6  7
        //0 ------------------- 8
        //  15 14 13 12 11 10 9

        // Mapping đơn giản hóa nhưng chính xác cao với ML Kit:
        val p1 = points[0]  // Khóe mắt trái
        val p4 = points[8]  // Khóe mắt phải (đuôi mắt)

        val p2 = points[4]  // Đỉnh trên giữa
        val p6 = points[12] // Đỉnh dưới giữa

        // Để mô phỏng p3-p5 như công thức (cặp dọc thứ 2), ta lấy cặp bên cạnh:
        val p3 = points[5] // hoặc 3
        val p5 = points[11] // hoặc 13

        // Tính các khoảng cách
        val dist_p2_p6 = euclideanDistance(p2, p6)
        val dist_p3_p5 = euclideanDistance(p3, p5)
        val dist_p1_p4 = euclideanDistance(p1, p4)

        // Tránh chia cho 0
        if (dist_p1_p4 == 0f) return 0f

        // Áp dụng công thức EAR = (|p2-p6| + |p3-p5|) / (2 * |p1-p4|)
        return (dist_p2_p6 + dist_p3_p5) / (2 * dist_p1_p4)
    }

    private fun drawOverlay(bitmap: Bitmap, face: Face, alertLevel: AlertLevel) {
        val overlayBitmap = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(overlayBitmap)

        drawBoundingBox(canvas, face, alertLevel)

        onOverlayUpdate(overlayBitmap)
    }

    private fun drawBoundingBox(canvas: Canvas, face: Face, alertLevel: AlertLevel) {
        val color = when (alertLevel) {
            AlertLevel.CRITICAL -> Color.RED
            AlertLevel.WARNING -> Color.YELLOW
            AlertLevel.NORMAL -> Color.GREEN
        }

        val paint = Paint().apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 4f
            isAntiAlias = true
        }

        // Get face bounding box
        val bounds = face.boundingBox
        val rect = RectF(
            bounds.left.toFloat(),
            bounds.top.toFloat(),
            bounds.right.toFloat(),
            bounds.bottom.toFloat()
        )

        // Add small padding
        val padding = 8f
        rect.left -= padding
        rect.top -= padding
        rect.right += padding
        rect.bottom += padding

        // Ensure box stays within screen bounds
        rect.left = maxOf(0f, rect.left)
        rect.top = maxOf(0f, rect.top)
        rect.right = minOf(canvas.width.toFloat(), rect.right)
        rect.bottom = minOf(canvas.height.toFloat(), rect.bottom)

        canvas.drawRect(rect, paint)
    }

    private fun handleNoFace(bitmap: Bitmap) {
        consecutiveClosedCount = 0

        currentState = currentState.copy(
            faceDetected = false,
            eyeAspectRatio = 0.0f,
            consecutiveClosedFrames = 0,
            alertLevel = AlertLevel.NORMAL
        )

        onStateChanged(currentState)
        onOverlayUpdate(null) // Clear overlay

        if (totalFrameCount % 30 == 0) {
            Log.d("DrowsinessDetector", "No face detected")
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun imageProxyToBitmap(imageProxy: ImageProxy): Bitmap? {
        return try {
            val image = imageProxy.image ?: return null

            // Simple conversion
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap != null) return bitmap

            // Fallback
            val yuvImage = android.graphics.YuvImage(
                bytes,
                android.graphics.ImageFormat.NV21,
                image.width,
                image.height,
                null
            )
            val out = java.io.ByteArrayOutputStream()
            yuvImage.compressToJpeg(
                android.graphics.Rect(0, 0, image.width, image.height),
                90,
                out
            )
            val imageBytes = out.toByteArray()
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
        } catch (e: Exception) {
            Log.e("DrowsinessDetector", "Bitmap conversion error", e)
            null
        }
    }

    fun close() {
        try {
            detector.close()
        } catch (e: Exception) {
            Log.e("DrowsinessDetector", "Error closing detector", e)
        }
    }
}
