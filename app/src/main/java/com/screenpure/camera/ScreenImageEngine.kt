package com.screenpure.camera

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ScreenImageEngine {

    enum class FilterStyle {
        PURE_WHITE_ORIGINAL, // 白底去灰 + 智能原色
        CRISP_DOCUMENT,      // 纯白文档锐化（文字更黑、背景更白）
        NATURAL_SOFT         // 自然原色 + 柔化像素点
    }

    /**
     * 核心图像管线（无横向扫描线、无频域波纹副作用）：
     * 1. 智能降采样（模拟中低像素传感器采样，把屏幕子像素红绿蓝缝隙自然融合）
     * 2. 自动白场去灰（统计高亮背景分位点，将翻拍发灰的屏幕底色还原为干净白色）
     * 3. 边缘感知轻度去颗粒 + 原色饱和度保持
     */
    fun process(
        source: Bitmap,
        targetLongEdge: Int,
        style: FilterStyle,
        whiteBoostPercent: Int
    ): Bitmap {
        // Step 1: 按目标像素档位做高质量双线性降采样（物理层面削弱高像素拍出的子像素点阵）
        val sampled = downsampleToLongEdge(source, targetLongEdge)
        val w = sampled.width
        val h = sampled.height
        val total = w * h
        if (total == 0) return sampled

        val pixels = IntArray(total)
        sampled.getPixels(pixels, 0, w, 0, 0, w, h)

        // Step 2: 采样统计亮度直方图，定位屏幕白底的“灰化基准值”
        val hist = IntArray(256)
        val step = max(1, total / 30000)
        var count = 0
        for (i in 0 until total step step) {
            val c = pixels[i]
            val lum = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            hist[lum.coerceIn(0, 255)]++
            count++
        }

        // 取 88% 高亮分位点作为白底参考亮度（例如发灰的 185~215 区域）
        val targetRank = (count * 0.88f).toInt()
        var acc = 0
        var whiteRef = 225
        for (b in 255 downTo 0) {
            acc += hist[b]
            if (acc >= targetRank) {
                whiteRef = b.coerceIn(160, 250)
                break
            }
        }

        val boost = (whiteBoostPercent / 100f).coerceIn(0f, 1f)
        val rawGain = 255f / whiteRef.toFloat()
        val gain = 1f + (rawGain - 1f) * (0.4f + 0.85f * boost)

        // 中性浅色向纯白收敛的起始阈值
        val whiteLiftStart = 255f * (0.64f - 0.24f * boost)

        val out = IntArray(total)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val c = pixels[idx]

                var r = Color.red(c) * gain
                var g = Color.green(c) * gain
                var b = Color.blue(c) * gain

                // Step 3: 3x3 边缘保持邻域混合（仅抹平微小像素颗粒，保留文字清晰笔画）
                if (x in 1 until (w - 1) && y in 1 until (h - 1)) {
                    val nLeft = pixels[idx - 1]
                    val nRight = pixels[idx + 1]
                    val nUp = pixels[idx - w]
                    val nDown = pixels[idx + w]

                    val avgR = (Color.red(nLeft) + Color.red(nRight) + Color.red(nUp) + Color.red(nDown)) * 0.25f * gain
                    val avgG = (Color.green(nLeft) + Color.green(nRight) + Color.green(nUp) + Color.green(nDown)) * 0.25f * gain
                    val avgB = (Color.blue(nLeft) + Color.blue(nRight) + Color.blue(nUp) + Color.blue(nDown)) * 0.25f * gain

                    val diff = (abs(r - avgR) + abs(g - avgG) + abs(b - avgB)) / 3f
                    val edgeLimit = when (style) {
                        FilterStyle.CRISP_DOCUMENT -> 16f
                        FilterStyle.PURE_WHITE_ORIGINAL -> 24f
                        FilterStyle.NATURAL_SOFT -> 32f
                    }
                    val mixStrength = when (style) {
                        FilterStyle.NATURAL_SOFT -> 0.55f
                        FilterStyle.PURE_WHITE_ORIGINAL -> 0.36f
                        FilterStyle.CRISP_DOCUMENT -> 0.28f
                    }

                    if (diff < edgeLimit) {
                        val weight = mixStrength * (1f - diff / edgeLimit)
                        r = r * (1f - weight) + avgR * weight
                        g = g * (1f - weight) + avgG * weight
                        b = b * (1f - weight) + avgB * weight
                    } else if (style == FilterStyle.CRISP_DOCUMENT) {
                        // 文档模式下对文字边缘做适度微锐化
                        r += (r - avgR) * 0.16f
                        g += (g - avgG) * 0.16f
                        b += (b - avgB) * 0.16f
                    }
                }

                // Step 4: 白底去灰 + 智能原色校准
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val chroma = maxC - minC

                // 判断是否属于低饱和度浅灰/偏色白底
                val neutrality = 1f - min(1f, chroma / max(22f, maxC * 0.26f))
                if (maxC > whiteLiftStart && neutrality > 0.32f) {
                    val t = ((maxC - whiteLiftStart) / max(18f, 255f - whiteLiftStart)).coerceIn(0f, 1f)
                    val pull = t * neutrality * (0.48f + 0.52f * boost)
                    r += (255f - r) * pull
                    g += (255f - g) * pull
                    b += (255f - b) * pull
                } else if (chroma > 26f) {
                    // 对屏幕上的彩色图标、按钮、进度条做轻微原色提纯，避免翻拍发淡
                    val avg = (r + g + b) / 3f
                    val satBoost = 1.12f
                    r = avg + (r - avg) * satBoost
                    g = avg + (g - avg) * satBoost
                    b = avg + (b - avg) * satBoost
                }

                // 文档模式压实深色字体
                if (style == FilterStyle.CRISP_DOCUMENT && maxC < 145f) {
                    r *= 0.85f
                    g *= 0.85f
                    b *= 0.85f
                }

                out[idx] = Color.rgb(
                    r.roundToInt().coerceIn(0, 255),
                    g.roundToInt().coerceIn(0, 255),
                    b.roundToInt().coerceIn(0, 255)
                )
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    private fun downsampleToLongEdge(src: Bitmap, maxLongEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longEdge = max(w, h)
        if (longEdge <= maxLongEdge) return src

        val scale = maxLongEdge.toFloat() / longEdge.toFloat()
        val newW = max(1, (w * scale).roundToInt())
        val newH = max(1, (h * scale).roundToInt())
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }
}
