// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.ui

import androidx.fragment.app.FragmentTransaction
import com.sii.browser.R

/** 页面切换统一转场：仅一段短淡入淡出（比滑动入场更安静，也更快）。 */
object NavAnim {
    fun apply(transaction: FragmentTransaction): FragmentTransaction =
        transaction.setCustomAnimations(
            R.anim.fade_in,
            R.anim.fade_out,
            R.anim.fade_in,
            R.anim.fade_out
        )
}
