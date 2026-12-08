package com.bettergi.pocket.recognition.area

import com.bettergi.pocket.recognition.ColorConversion
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.IntSize
import com.bettergi.pocket.recognition.OcrText
import com.bettergi.pocket.recognition.RecognitionObject
import com.bettergi.pocket.recognition.RecognitionTypes
import com.bettergi.pocket.recognition.ocr.IOcrService
import com.bettergi.pocket.recognition.ocr.OcrFactory
import com.bettergi.pocket.recognition.opencv.MatchTemplateHelper
import com.bettergi.pocket.recognition.opencv.MatOps
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.round

/** 一块需要释放的图像；[owned] 为 false 时只是视图，调用方不能释放。 */
class OwnedMat(val mat: Mat, val owned: Boolean) {
    fun releaseIfOwned() {
        if (owned) mat.release()
    }
}

open class ImageRegion(
    srcMat: Mat,
    x: Int,
    y: Int,
    prev: Region? = null,
    prevConverter: NodeConverter? = null,
    private val ownsMat: Boolean = true,
    protected val ocrService: IOcrService = OcrFactory.default,
) : Region(x, y, srcMat.cols(), srcMat.rows(), prev, prevConverter) {
    var srcMat: Mat = srcMat
        private set

    private var released: Boolean = false

    /**
     * 搜索空间尺寸。默认等于 [srcMat]；ROI 局部缩放时是 1920 基准尺寸，
     * 这样参考画布换算、模板尺寸和匹配分数都与「整帧先缩放」完全一致，但不再整帧 resize。
     */
    protected open val searchWidth: Int get() = srcMat.cols()
    protected open val searchHeight: Int get() = srcMat.rows()

    /** 取搜索空间里某块 ROI 的可匹配图像。默认是 [srcMat] 的 ROI 视图。 */
    protected open fun materializeSearchRoi(roi: IntRect): OwnedMat =
        if (roi.isDefault()) OwnedMat(srcMat, false) else OwnedMat(MatOps.roiView(srcMat, roi), true)

    fun deriveCrop(x: Int, y: Int, w: Int, h: Int): ImageRegion {
        val rect = IntRect(x, y, w, h).clampTo(srcMat.cols(), srcMat.rows())
        if (rect.width <= 0 || rect.height <= 0) {
            throw IllegalArgumentException(
                "DeriveCrop 裁剪区域无效: ($x,$y,$w,$h)，图像大小: ${srcMat.cols()}x${srcMat.rows()}",
            )
        }
        return ImageRegion(
            srcMat = MatOps.roiView(srcMat, rect),
            x = rect.x,
            y = rect.y,
            prev = this,
            prevConverter = TranslationConverter(rect.x, rect.y),
            ownsMat = true,
            ocrService = ocrService,
        )
    }

    fun deriveCrop(rect: IntRect): ImageRegion = deriveCrop(rect.x, rect.y, rect.width, rect.height)

    fun find(ro: RecognitionObject): Region {
        return when (ro.recognitionType) {
            RecognitionTypes.TemplateMatch -> findTemplate(ro)
            RecognitionTypes.OcrMatch -> findOcrMatch(ro)
            RecognitionTypes.Ocr, RecognitionTypes.ColorRangeAndOcr -> findOcr(ro)
            else -> throw IllegalArgumentException("ImageRegion不支持的识别类型${ro.recognitionType}")
        }
    }

    fun findMulti(ro: RecognitionObject): List<Region> {
        return when (ro.recognitionType) {
            RecognitionTypes.TemplateMatch -> findTemplateMulti(ro)
            RecognitionTypes.Ocr -> findOcrMulti(ro)
            else -> throw IllegalArgumentException("RectArea多目标识别不支持的识别类型${ro.recognitionType}")
        }
    }

    fun exists(ro: RecognitionObject): Boolean = find(ro).isExist()

    private fun findTemplate(ro: RecognitionObject): Region {
        val template = requiredTemplate(ro)

        val search = resolveSearch(ro) ?: return Region()
        var ownedSource: Mat? = null
        var ownedRoi: OwnedMat? = null
        var ownedTemplate: Mat? = null
        var ownedMask: Mat? = null
        try {
            val roiView = materializeSearchRoi(search.effectiveRoi).also { ownedRoi = it }.mat
            // 灰度/二值化只对 ROI 做：整帧灰度既浪费又会被 ROI 之外的内容拖慢。
            val source = roiMatchSource(ro, roiView).also { if (it !== roiView) ownedSource = it }
            val roi = source

            val effectiveTemplate = effectiveTemplate(ro, template, search).also {
                if (it !== template) ownedTemplate = it
            }
            val effectiveMask = effectiveMask(ro.maskMat, effectiveTemplate).also {
                if (it != null && it !== ro.maskMat) ownedMask = it
            }

            if (roi.cols() < effectiveTemplate.cols() || roi.rows() < effectiveTemplate.rows()) {
                return Region()
            }

            val match = MatchTemplateHelper.findBestMatch(
                roi,
                effectiveTemplate,
                ro.templateMatchMode,
                effectiveMask,
                ro.threshold,
            ) ?: return Region()

            val hitRect = IntRect(
                match.x + search.effectiveRoi.x,
                match.y + search.effectiveRoi.y,
                effectiveTemplate.cols(),
                effectiveTemplate.rows(),
            )
            val hit = derive(hitRect.x, hitRect.y, hitRect.width, hitRect.height)
            hit.matchScore = match.score
            return hit
        } finally {
            ownedRoi?.releaseIfOwned()
            ownedSource?.release()
            ownedTemplate?.release()
            ownedMask?.release()
        }
    }

    private fun findTemplateMulti(ro: RecognitionObject): List<Region> {
        val template = requiredTemplate(ro)

        val search = resolveSearch(ro) ?: return emptyList()
        var ownedSource: Mat? = null
        var ownedRoi: OwnedMat? = null
        var ownedTemplate: Mat? = null
        var ownedMask: Mat? = null
        try {
            val roiView = materializeSearchRoi(search.effectiveRoi).also { ownedRoi = it }.mat
            val source = roiMatchSource(ro, roiView).also { if (it !== roiView) ownedSource = it }
            val roi = source

            val effectiveTemplate = effectiveTemplate(ro, template, search).also {
                if (it !== template) ownedTemplate = it
            }
            val effectiveMask = effectiveMask(ro.maskMat, effectiveTemplate).also {
                if (it != null && it !== ro.maskMat) ownedMask = it
            }

            if (roi.cols() < effectiveTemplate.cols() || roi.rows() < effectiveTemplate.rows()) {
                return emptyList()
            }

            return MatchTemplateHelper.findMatches(
                roi,
                effectiveTemplate,
                ro.templateMatchMode,
                effectiveMask,
                ro.threshold,
                ro.maxMatchCount,
            ).map { match ->
                val hitRect = IntRect(
                    match.x + search.effectiveRoi.x,
                    match.y + search.effectiveRoi.y,
                    effectiveTemplate.cols(),
                    effectiveTemplate.rows(),
                )
                derive(hitRect.x, hitRect.y, hitRect.width, hitRect.height).also { it.matchScore = match.score }
            }
        } finally {
            ownedRoi?.releaseIfOwned()
            ownedSource?.release()
            ownedTemplate?.release()
            ownedMask?.release()
        }
    }

    private fun findOcrMatch(ro: RecognitionObject): Region {
        if (ro.allContainMatchText.isEmpty() && ro.oneContainMatchText.isEmpty() && ro.regexMatchText.isEmpty()) {
            throw IllegalArgumentException("[OCR]识别对象${ro.name}的匹配文本不能全为空")
        }
        val search = resolveSearch(ro) ?: return Region()
        val ownedRoi = materializeSearchRoi(search.effectiveRoi)
        try {
            val result = ocrService.recognize(ownedRoi.mat)
            val text = OcrText.normalize(result.text, ro.replaceDictionary)
            return if (OcrText.matches(text, ro.allContainMatchText, ro.oneContainMatchText, ro.regexMatchText)) {
                derive(search.effectiveRoi.takeUnless { it.isDefault() } ?: IntRect(0, 0, searchWidth, searchHeight))
            } else {
                Region()
            }
        } finally {
            ownedRoi.releaseIfOwned()
        }
    }

    private fun findOcr(ro: RecognitionObject): Region {
        val search = resolveSearch(ro) ?: return Region()
        val ownedRoi = materializeSearchRoi(search.effectiveRoi)
        var colorConverted: Mat? = null
        var colorMasked: Mat? = null
        try {
            var roi = ownedRoi.mat
            if (ro.recognitionType == RecognitionTypes.ColorRangeAndOcr) {
                val converted = if (ro.colorConversion == ColorConversion.None) {
                    roi
                } else {
                    MatOps.convertColor(roi, ro.colorConversion).also { colorConverted = it }
                }
                colorMasked = MatOps.inRange(converted, ro.lowerColor, ro.upperColor)
                roi = colorMasked
            }
            val result = ocrService.recognize(roi)
            val text = OcrText.normalize(result.text, ro.replaceDictionary)
            if (text.isEmpty()) {
                return Region()
            }
            val hit = derive(search.effectiveRoi.takeUnless { it.isDefault() } ?: IntRect(0, 0, searchWidth, searchHeight))
            hit.text = text
            return hit
        } finally {
            ownedRoi.releaseIfOwned()
            colorConverted?.release()
            colorMasked?.release()
        }
    }

    private fun findOcrMulti(ro: RecognitionObject): List<Region> {
        val search = resolveSearch(ro) ?: return emptyList()
        val ownedRoi = materializeSearchRoi(search.effectiveRoi)
        try {
            val roi = ownedRoi.mat
            val result = ocrService.recognize(roi)
            val offsetX = if (search.effectiveRoi.isDefault()) 0 else search.effectiveRoi.x
            val offsetY = if (search.effectiveRoi.isDefault()) 0 else search.effectiveRoi.y
            return result.regions.mapNotNull { ocrRegion ->
                val clamped = ocrRegion.rect.clampTo(roi.cols(), roi.rows())
                if (clamped.isEmpty()) {
                    null
                } else {
                    val rect = clamped.offset(offsetX, offsetY)
                    derive(rect).also {
                        it.text = OcrText.applyReplacements(ocrRegion.text, ro.replaceDictionary)
                    }
                }
            }
        } finally {
            ownedRoi.releaseIfOwned()
        }
    }

    private fun resolveSearch(ro: RecognitionObject): ReferenceSearchResult? {
        return ReferenceSearch.tryGetRegion(
            srcWidth = searchWidth,
            srcHeight = searchHeight,
            roi = ro.regionOfInterest,
            referenceImageSize = ro.referenceImageSize,
            referenceBoundingBox = ro.referenceBoundingBox,
            searchOptions = ro.searchOptions,
            canUseReferenceSearch = canUseReferenceSearch(),
            recognitionType = ro.recognitionType,
            uiGeometry = GameUiCalibration.current,
        )
    }

    private fun canUseReferenceSearch(): Boolean {
        return this is GameCaptureRegion ||
            (prev is GameCaptureRegion && prevConverter is ScaleConverter)
    }

    private fun requiredTemplate(ro: RecognitionObject): Mat {
        val template = if (ro.use3Channels) ro.templateImageMat else ro.templateImageGreyMat
        return template
            ?: throw IllegalArgumentException("[TemplateMatch]识别对象${ro.name}的模板图片不能为null")
    }

    /** 匹配源只对 ROI 生成：整帧灰度既浪费，ROI 之外的内容也用不上。 */
    private fun roiMatchSource(ro: RecognitionObject, roi: Mat): Mat {
        if (ro.use3Channels) {
            return roi
        }
        val gray = MatOps.bgrToGray(roi)
        if (!ro.useBinaryMatch) {
            return gray
        }
        return try {
            MatOps.binary(gray, ro.binaryThreshold)
        } finally {
            gray.release()
        }
    }

    private fun effectiveTemplate(
        ro: RecognitionObject,
        template: Mat,
        search: ReferenceSearchResult,
    ): Mat {
        if (!search.usedReferenceSearch) {
            return template
        }
        val target = search.effectiveTemplateSize
            ?: ro.referenceBoundingBox?.let { ReferenceSearch.scaledTemplateSize(it, search.scale) }
            ?: return template
        return MatOps.resize(template, target)
    }

    private fun effectiveMask(mask: Mat?, effectiveTemplate: Mat): Mat? {
        if (mask == null || (mask.cols() == effectiveTemplate.cols() && mask.rows() == effectiveTemplate.rows())) {
            return mask
        }
        return MatOps.resize(
            mask,
            com.bettergi.pocket.recognition.IntSize(effectiveTemplate.cols(), effectiveTemplate.rows()),
            Imgproc.INTER_NEAREST,
        )
    }

    internal fun releaseOwnedMats() {
        if (released) return
        released = true
        if (ownsMat) {
            srcMat.release()
        }
    }

    override fun close() {
        releaseOwnedMats()
        super.close()
    }
}

class GameCaptureRegion(
    srcMat: Mat,
    x: Int,
    y: Int,
    prev: Region? = null,
    prevConverter: NodeConverter? = null,
    ocrService: IOcrService = OcrFactory.default,
) : ImageRegion(srcMat, x, y, prev, prevConverter, ownsMat = true, ocrService = ocrService) {

    /**
     * 捕获宽大于 1920 时整帧缩到 1080P 宽，坐标通过 [ScaleConverter] 回到原生分辨率。
     * 主流程已改用 [RoiLocalRegion]；这里保留给对拍测试和需要整帧缩放的旧路径。
     */
    fun deriveTo1080P(): ImageRegion {
        if (width <= 1920) {
            return this
        }
        val scale = width / 1920.0
        val resized = Mat()
        Imgproc.resize(srcMat, resized, Size(1920.0, height / scale))
        releaseOwnedMats()
        return ImageRegion(
            srcMat = resized,
            x = 0,
            y = 0,
            prev = this,
            prevConverter = ScaleConverter(scale),
            ownsMat = true,
            ocrService = ocrService,
        )
    }

    fun to1080PPos(nativeX: Double, nativeY: Double): Pair<Int, Int> {
        val scale = if (width > 1920) width / 1920.0 else 1.0
        return round(nativeX / scale).toInt() to round(nativeY / scale).toInt()
    }
}

/**
 * 宽于 1920 时的识别区域：**坐标空间与 [GameCaptureRegion.deriveTo1080P] 完全一致**（1920 基准），
 * 但不再整帧 resize——只把实际要匹配的那块 ROI 从原生帧裁出来再缩放。
 *
 * 命中结果的 `.x/.y` 仍是基准坐标，`toNativeCaptureRect()` / `centerOnNativeCapture()` 经
 * [ScaleConverter] 回到原生分辨率，调用方无需改动。
 */
class RoiLocalRegion(
    private val nativeRegion: GameCaptureRegion,
    ocrService: IOcrService = OcrFactory.default,
) : ImageRegion(
    srcMat = nativeRegion.srcMat,
    x = 0,
    y = 0,
    prev = nativeRegion,
    prevConverter = ScaleConverter(nativeRegion.width / BASELINE_WIDTH.toDouble()),
    ownsMat = false,
    ocrService = ocrService,
) {
    private val scale: Double = nativeRegion.width / BASELINE_WIDTH.toDouble()

    init {
        // Region 的宽高来自 srcMat（原生尺寸），这里改写成搜索空间尺寸，
        // 让模板加载与参考画布换算和「整帧缩放」保持一致。
        width = BASELINE_WIDTH
        height = round(nativeRegion.height / scale).toInt()
    }

    override val searchWidth: Int get() = BASELINE_WIDTH

    override val searchHeight: Int get() = height

    /**
     * 只把需要匹配的那块 ROI 从原生帧取样出来，采样几何与「整帧 resize 后裁 ROI」完全一致：
     * `dst(x) = src((x + roi.x + 0.5) * scale - 0.5)`，与 `Imgproc.resize` 的像素中心约定相同。
     * 用 `warpAffine` + `WARP_INVERSE_MAP` 实现，避免 crop 后再 resize 带来的拉伸和分数漂移。
     */
    override fun materializeSearchRoi(roi: IntRect): OwnedMat {
        val target = if (roi.isDefault()) IntRect(0, 0, searchWidth, searchHeight) else roi
        val matrix = Mat.zeros(2, 3, CvType.CV_64F)
        matrix.put(0, 0, scale, 0.0, (target.x + 0.5) * scale - 0.5)
        matrix.put(1, 0, 0.0, scale, (target.y + 0.5) * scale - 0.5)
        val dst = Mat()
        return try {
            Imgproc.warpAffine(
                srcMat,
                dst,
                matrix,
                Size(target.width.toDouble(), target.height.toDouble()),
                Imgproc.INTER_LINEAR or Imgproc.WARP_INVERSE_MAP,
                Core.BORDER_REPLICATE,
            )
            OwnedMat(dst, true)
        } catch (t: Throwable) {
            dst.release()
            throw t
        } finally {
            matrix.release()
        }
    }

    private companion object {
        const val BASELINE_WIDTH = 1920
    }
}
