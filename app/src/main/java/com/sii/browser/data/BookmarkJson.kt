// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.data

import com.sii.browser.data.db.BookmarkFolder
import com.sii.browser.data.db.BookmarkItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * 书签 JSON 备份：保留文件夹层级与排序，供 Sii 原样恢复。
 * HTML 是与其它浏览器交换用的通用格式，JSON 是本应用的完整备份格式。
 *
 * **不包含私密书签**（`secret = 1`）：私密书签用 [SecretBookmarkFile] 单独加密导出，
 * 明文 JSON 落 Download 目录任何应用都能读，混进来等于把秘密摊开。
 */
object BookmarkJson {

    private const val FORMAT = "sii-bookmarks"
    private const val VERSION = 1

    /** 供 [SecretBookmarkFile] 复用，避免两处字面量各写一份。 */
    const val PLAIN_FORMAT = FORMAT

    data class FolderDto(val id: String, val title: String, val parent: String?, val order: Int)
    data class ItemDto(val title: String, val url: String, val folder: String?, val order: Int)
    data class Document(val folders: List<FolderDto>, val items: List<ItemDto>)

    fun export(items: List<BookmarkItem>, folders: List<BookmarkFolder>): String {
        val folderArray = JSONArray()
        folders.sortedWith(compareBy({ it.parentFolderId ?: "" }, { it.ordering })).forEach { folder ->
            folderArray.put(
                JSONObject()
                    .put("id", folder.id)
                    .put("title", folder.title)
                    .put("parent", folder.parentFolderId ?: JSONObject.NULL)
                    .put("order", folder.ordering)
            )
        }
        val itemArray = JSONArray()
        items.sortedWith(compareBy({ it.folderId ?: "" }, { it.ordering })).forEach { item ->
            itemArray.put(
                JSONObject()
                    .put("title", item.title)
                    .put("url", item.url)
                    .put("folder", item.folderId ?: JSONObject.NULL)
                    .put("order", item.ordering)
            )
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("exportedAt", System.currentTimeMillis())
            .put("folders", folderArray)
            .put("items", itemArray)
            .toString(2)
    }

    /** 内容是否是本应用的 JSON 备份（导入时用于与 HTML 区分）。 */
    fun looksLikeJson(text: String): Boolean {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{")) return false
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return false
        return json.optString("format") == FORMAT ||
            json.has("folders") || json.has("items")
    }

    fun parse(text: String): Document? = runCatching {
        val json = JSONObject(text.trimStart())
        // 格式是否合法只看 format 字段，不看内容是否为空：
        // 之前「空数组 = 解析失败」，导致导出空备份（或只有私密书签时）再导入报「格式不对」。
        val format = json.optString("format")
        if (format.isNotBlank() && format != FORMAT) return@runCatching null
        if (!json.has("folders") && !json.has("items")) return@runCatching null
        val folderArray = json.optJSONArray("folders") ?: JSONArray()
        val itemArray = json.optJSONArray("items") ?: JSONArray()
        val folders = (0 until folderArray.length()).map { index ->
            val obj = folderArray.optJSONObject(index) ?: JSONObject()
            val id = obj.optString("id")
            if (id.isBlank()) return@map null
            FolderDto(
                id = id,
                title = obj.optString("title").ifBlank { id },
                parent = obj.optString("parent").takeIf { it.isNotBlank() && it != "null" },
                order = obj.optInt("order", index)
            )
        }.filterNotNull()
        val items = (0 until itemArray.length()).map { index ->
            val obj = itemArray.optJSONObject(index) ?: JSONObject()
            val url = obj.optString("url").trim()
            if (url.isBlank()) return@map null
            ItemDto(
                title = obj.optString("title").ifBlank { url },
                url = url,
                folder = obj.optString("folder").takeIf { it.isNotBlank() && it != "null" },
                order = obj.optInt("order", index)
            )
        }.filterNotNull()
        // 空备份也是合法的：返回空文档，由调用方提示「没有书签」而不是「格式不对」。
        Document(folders, items)
    }.getOrNull()
}