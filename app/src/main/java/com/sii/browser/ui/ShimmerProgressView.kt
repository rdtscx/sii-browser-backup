// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import androidx.core.graphics.ColorUtils
import com.sii.browser.R

/**
 * 下载进度条「渐变」样式：细条填充，只随真实进度变化。
 *
 * 原有的循环高光扫过已去掉（下载中常驻的循环动效只是装饰）；
 * 进度本身是唯一动的东西，setRunning 保留为无副作用接口。
 */
class ShimmerProgressView(context: Context) : View(context) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var percent = 0f

    init {
        fillPaint.color = ThemeAccent.color(context)
        trackPaint.color = ColorUtils.setAlphaComponent(context.getColor(R.color.line), 90)
    }

    fun setProgressPercent(value: Int) {
        val next = value.coerceIn(0, 100) / 100f
        if (next == percent) return
        percent = next
        invalidate()
    }

    /** 保留接口：不再有循环动效。 */
    fun setRunning(running: Boolean) {
    }

    override fun onDraw(canvas: Canvas) {
        val radius = height / 2f
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, trackPaint)
        if (percent <= 0f) return
        canvas.save()
        canvas.clipRect(0f, 0f, width * percent, height.toFloat())
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, fillPaint)
        canvas.restore()
    }
}
