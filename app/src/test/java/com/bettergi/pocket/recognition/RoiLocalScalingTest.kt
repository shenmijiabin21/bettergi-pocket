package com.bettergi.pocket.recognition

import com.bettergi.pocket.recognition.area.GameCaptureRegion
import com.bettergi.pocket.recognition.area.ImageRegion
import com.bettergi.pocket.recognition.area.RoiLocalRegion
import com.bettergi.pocket.recognition.opencv.OpenCvRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgcodecs.Imgcodecs
import java.io.File
import kotlin.math.abs

/**
 * ROI 局部缩放与「整帧先缩到 1920 宽」的对拍。
 * 两者的坐标空间相同（都是 1920 基准），命中位置与分数只允许有插值带来的微小差异。
 */
class RoiLocalScalingTest {

    @Test
    fun `单目标命中与分数一致`() {
        val talk = loadObject("TalkHistory")
        val legacy = legacyRegion().find(talk)
        val local = localRegion().find(talk)

        assertTrue("整帧路径应命中", legacy.isExist())
        assertTrue("局部路径应命中", local.isExist())
        assertRectClose(legacy.toRect(), local.toRect())
        assertScoreClose(legacy.matchScore, local.matchScore)
    }

    @Test
    fun `多目标命中数量与位置一致`() {
        val chat = loadObject("ChatIcon").apply { maxMatchCount = 8 }
        val legacy = legacyRegion().findMulti(chat)
        val local = localRegion().findMulti(chat)

        assertEquals("命中数量应一致", legacy.size, local.size)
        assertTrue("应至少命中一个选项", legacy.isNotEmpty())
        legacy.zip(local).forEach { (a, b) ->
            assertRectClose(a.toRect(), b.toRect())
            assertScoreClose(a.matchScore, b.matchScore)
        }
    }

    @Test
    fun `局部缩放保持原生帧不做整帧 resize`() {
        val region = localRegion()
        // 识别坐标空间仍是 1920 基准，但底层 Mat 保持原生尺寸。
        assertEquals(RECOGNITION_WIDTH, region.width)
        assertEquals(NATIVE_WIDTH, region.srcMat.cols())
        assertEquals(NATIVE_HEIGHT, region.srcMat.rows())
    }

    @Test
    fun `原生坐标换算与整帧路径一致`() {
        val talk = loadObject("TalkHistory")
        val legacy = legacyRegion().find(talk)
        val local = localRegion().find(talk)

        assertRectClose(legacy.toNativeCaptureRect(), local.toNativeCaptureRect(), tolerance = 2)
    }

    private fun legacyRegion(): ImageRegion = GameCaptureRegion(loadShotBgr(), 0, 0).deriveTo1080P()

    private fun localRegion(): ImageRegion = RoiLocalRegion(GameCaptureRegion(loadShotBgr(), 0, 0))

    private fun assertRectClose(expected: IntRect, actual: IntRect, tolerance: Int = POSITION_TOLERANCE) {
        val dx = abs(expected.x - actual.x)
        val dy = abs(expected.y - actual.y)
        val dw = abs(expected.width - actual.width)
        val dh = abs(expected.height - actual.height)
        assertTrue(
            "命中位置偏差过大：整帧=$expected 局部=$actual",
            dx <= tolerance && dy <= tolerance && dw <= tolerance && dh <= tolerance,
        )
    }

    private fun assertScoreClose(expected: Double?, actual: Double?) {
        if (expected == null || actual == null) {
            assertEquals("分数应同时为空", expected, actual)
            return
        }
        assertTrue("分数偏差过大：整帧=$expected 局部=$actual", abs(expected - actual) <= SCORE_TOLERANCE)
    }

    private fun loadObject(objectName: String): RecognitionObject {
        val dir = autoSkipDir()
        return RecognitionObjectJsonLoader.load(
            json = File(dir, "Recognition.json").readText(Charsets.UTF_8),
            objectName = objectName,
            context = RecognitionObjectJsonLoadContext(
                captureWidth = RECOGNITION_WIDTH,
                captureHeight = RECOGNITION_HEIGHT,
                templateLoader = { fileName, _ -> decodeAsset(File(dir, fileName)) },
            ),
        )
    }

    private fun loadShotBgr(): Mat = decodeAsset(shotFile())

    private fun decodeAsset(file: File): Mat {
        val bytes = file.readBytes()
        val encoded = Mat(1, bytes.size, CvType.CV_8UC1)
        encoded.put(0, 0, bytes)
        val decoded = Imgcodecs.imdecode(encoded, Imgcodecs.IMREAD_COLOR)
        encoded.release()
        assertTrue("failed to decode ${file.name}", !decoded.empty())
        return decoded
    }

    private fun autoSkipDir(): File = listOf(
        File("src/main/assets/recognition/AutoSkip"),
        File("app/src/main/assets/recognition/AutoSkip"),
    ).first { it.isDirectory }

    private fun shotFile(): File {
        val resource = RoiLocalScalingTest::class.java.getResource("/autoskip_2400x1080.jpeg")
        if (resource != null && resource.protocol == "file") {
            return File(resource.toURI())
        }
        return listOf(
            File("src/test/resources/autoskip_2400x1080.jpeg"),
            File("app/src/test/resources/autoskip_2400x1080.jpeg"),
        ).first { it.isFile }
    }

    companion object {
        private const val NATIVE_WIDTH = 2400
        private const val NATIVE_HEIGHT = 1080
        private val SCALE = CaptureScale.fromCaptureSize(NATIVE_WIDTH, NATIVE_HEIGHT)
        private val RECOGNITION_WIDTH = SCALE.recognitionWidth
        private val RECOGNITION_HEIGHT = SCALE.recognitionHeight

        /** ROI 边界插值取样不同，允许 1 像素偏差。 */
        private const val POSITION_TOLERANCE = 1
        private const val SCORE_TOLERANCE = 0.02

        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            assertTrue("OpenCV failed to load for JVM unit tests", OpenCvRuntime.ensureLoaded())
        }
    }
}
