package com.zhizhi.reader.ui.shelf

import androidx.annotation.DrawableRes
import com.zhizhi.reader.R

/**
 * U-06a / U-09 pluggable bookshelf growth artwork slots (candidates A / B / C, 4 stages 0..3).
 */
object GrowthArt {
    /**
     * A book with known unit counts is only truly completed when every unit has been read
     * (prevents 199/200 rounding to 100% from prematurely showing "已学完" or final bloom).
     */
    fun isCompleted(progressPercent: Int, readUnitCount: Int = 0, unitCount: Int = 0): Boolean =
        if (unitCount > 0) readUnitCount >= unitCount else progressPercent >= 100

    fun displayPercent(progressPercent: Int, readUnitCount: Int = 0, unitCount: Int = 0): Int {
        val clamped = progressPercent.coerceIn(0, 100)
        return if (unitCount > 0 && readUnitCount < unitCount && clamped >= 100) 99 else clamped
    }

    fun stageIndex(progressPercent: Int, readUnitCount: Int = 0, unitCount: Int = 0): Int = when {
        isCompleted(progressPercent, readUnitCount, unitCount) -> 3
        progressPercent >= 65 -> 2
        progressPercent >= 25 -> 1
        else -> 0
    }

    @DrawableRes
    fun drawableFor(
        style: String,
        progressPercent: Int,
        readUnitCount: Int = 0,
        unitCount: Int = 0
    ): Int {
        val stage = stageIndex(progressPercent, readUnitCount, unitCount)
        return when (style) {
            "A" -> when (stage) {
                0 -> R.drawable.zz_growth_a_0
                1 -> R.drawable.zz_growth_a_1
                2 -> R.drawable.zz_growth_a_2
                else -> R.drawable.zz_growth_a_3
            }
            "B" -> when (stage) {
                0 -> R.drawable.zz_growth_b_0
                1 -> R.drawable.zz_growth_b_1
                2 -> R.drawable.zz_growth_b_2
                else -> R.drawable.zz_growth_b_3
            }
            else -> when (stage) {
                0 -> R.drawable.zz_growth_c_0
                1 -> R.drawable.zz_growth_c_1
                2 -> R.drawable.zz_growth_c_2
                else -> R.drawable.zz_growth_c_3
            }
        }
    }

    fun styleLabel(style: String): String = when (style) {
        "A" -> "圆润小种子萌芽"
        "B" -> "压花叶脉渐染"
        else -> "日系斜枝开花"
    }
}
