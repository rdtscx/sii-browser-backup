// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 书签条目。
 */
@Entity(tableName = "bookmark_items")
data class BookmarkItem(
    @PrimaryKey val id: String,
    val url: String,
    val title: String,
    @ColumnInfo(name = "folder_id") val folderId: String?,
    val ordering: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "last_updated_at") val updatedAt: Long,
    val pinned: Int = 0,
    @ColumnInfo(name = "last_opened_at") val lastOpenedAt: Long = 0,
    /**
     * 私密书签标记：1 = 只在「私密书签」页可见。
     *
     * **所有普通查询都在 DAO 里带 `secret = 0`**，不依赖调用方自觉过滤 ——
     * 新增代码（搜索建议、目录页、导出、MCP、统计）只要走普通方法就天然读不到。
     *
     * `defaultValue` 必须和 MIGRATION_12_13 里的 `DEFAULT 0` 一致，否则 Room 迁移校验会报
     * 「Migration didn't properly handle bookmark_items」。
     */
    @ColumnInfo(name = "secret", defaultValue = "0") val secret: Int = 0
)

/** 文件夹内的条目数（书签或子文件夹）。 */
data class FolderItemCount(
    @ColumnInfo(name = "folder_id") val folderId: String?,
    val count: Int
)

/**
 * 书签文件夹。
 */
@Entity(tableName = "bookmark_folders")
data class BookmarkFolder(
    @PrimaryKey val id: String,
    val title: String,
    @ColumnInfo(name = "parent_folder_id") val parentFolderId: String?,
    val ordering: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "last_updated_at") val updatedAt: Long,
    /**
     * 私密文件夹标记：1 = 只在「私密书签」页可见。
     *
     * 与 [BookmarkItem.secret] 同一套思路：普通查询在 DAO 里带 `secret = 0`，
     * 不依赖调用方过滤。整个私密子树（含父级链路）都必须是 1，
     * 否则会出现「私密文件夹挂在普通文件夹下」的泄漏路径。
     *
     * `defaultValue` 必须和 MIGRATION_13_14 里的 `DEFAULT 0` 一致。
     */
    @ColumnInfo(name = "secret", defaultValue = "0") val secret: Int = 0
)

/**
 * 浏览历史。
 */
@Entity(tableName = "history")
data class HistoryItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val url: String,
    val title: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
)