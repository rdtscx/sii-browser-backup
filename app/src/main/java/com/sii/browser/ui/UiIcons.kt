// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.ui

import android.content.Context
import android.content.res.ColorStateList
import android.widget.ImageView
import android.widget.LinearLayout
import com.sii.browser.R

/**
 * 线图标（= 界面里所有行尾箭头 / 关闭 / 拖动把手 / 新增按钮的统一出处）。
 *
 * 一套 24dp 画布、1.8 描边、无自带颜色（只由 tint 决定）。
 * 描边色默认取 text_secondary（次要文字角色），永不给图标单独的彩色。
 */
object UiIcons {

    /** 24dp 画布上的 20dp 显示尺寸：图标在行内垂直居中，四边留白不挤压。 */
    const val DEFAULT_SIZE_DP = 20

    fun view(
        context: Context,
        res: Int,
        sizeDp: Int = DEFAULT_SIZE_DP,
        tint: Int = context.getColor(R.color.text_secondary),
        paddingDp: Int = 0
    ): ImageView = ImageView(context).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        if (paddingDp > 0) setPadding(paddingDp, paddingDp, paddingDp, paddingDp)
        layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
        contentDescription = null
    }

    /** 行尾箭头（右），可选左侧间距。 */
    fun chevron(
        context: Context,
        marginStartDp: Int = 0
    ): ImageView = view(context, R.drawable.ic_chevron_right).apply {
        (layoutParams as? LinearLayout.LayoutParams)?.let { it.marginStart = dp(context, marginStartDp) }
    }

    /** 关闭按钮。 */
    fun close(
        context: Context,
        tint: Int = context.getColor(R.color.text_secondary)
    ): ImageView = view(context, R.drawable.ic_close, tint = tint)

    /** 拖动把手（三横线）。 */
    fun grip(context: Context): ImageView = view(context, R.drawable.ic_grip)

    /** 新增（加号）。 */
    fun plus(context: Context): ImageView = view(context, R.drawable.ic_plus)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
