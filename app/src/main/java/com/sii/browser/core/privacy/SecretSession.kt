// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.core.privacy

/**
 * 私密书签的解锁状态。**全应用唯一的真相源。**
 *
 * 为什么要单独抽出来、而不是各页各存一个 `unlocked` 布尔：
 * 上一版只把私密页的「列表渲染」挡在验证后面，⋮ 菜单在锁定态仍可点，
 * 于是「清空 / 全部移出 / 导出」全都不需要验证。根因是**验证被做成了 UI 装饰**。
 *
 * 现在的规则：
 * - 这里只存「解锁时间戳」，`0` 表示锁定；
 * - [com.sii.browser.data.BookmarkRepository] 的私密方法在入口处检查 [isUnlocked]，
 *   未解锁直接返回空 / 不执行。**数据层自己把关，UI 忘了判断也泄漏不了。**
 * - 离开私密页、回浏览器、切后台，一律 [lock]。
 */
object SecretSession {

    @Volatile
    private var unlockedAt: Long = 0L

    /** 是否已解锁。 */
    fun isUnlocked(): Boolean = unlockedAt > 0L

    /** 验证成功后调用。 */
    fun unlock() {
        unlockedAt = System.currentTimeMillis()
    }

    /** 上锁。任何离开私密场景的时机都要调，重复调用无副作用。 */
    fun lock() {
        unlockedAt = 0L
    }
}