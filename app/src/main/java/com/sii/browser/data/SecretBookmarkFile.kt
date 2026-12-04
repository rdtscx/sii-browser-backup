// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.data

import com.sii.browser.data.db.BookmarkItem
import com.sii.browser.data.db.BookmarkFolder
import org.json.JSONArray
import org.json.JSONObject

/**
 * 私密书签的加密备份。
 *
 * 为什么不混进普通的 `BookmarkJson`：普通书签导出是明文 JSON，落在 Download 目录，
 * 任何应用都能读。私密书签的整个意义就是不让别人看到，所以单独走一条链路：
 *
 * ```
 * 用户输入密码 → PBKDF2 派生密钥（复用 [ExportCrypto]）
 *              → AES/GCM 加密一份 BookmarkJson 结构
 *              → 外面再包一层 { "format": "sii-secret-bookmarks", "encrypted": true, ... }
 * ```
 *
 * 外层保留明文 `format` 字段，只是为了导入时能识别出「这是私密书签备份」并提示输入密码，
 * 真正的 URL 与标题全在密文里。
 */
object SecretBookmarkFile {

    /** 与普通书签备份区分开，导入时据此判断要不要要密码。 */
    const val FORMAT = "sii-secret-bookmarks"

    /** 内容是否是私密书签备份（只需要看外层，不需要密码）。 */
    fun looksLikeSecret(text: String): Boolean = runCatching {
        val json = JSONObject(text.trimStart())
        json.optString("format") == FORMAT ||
            (json.optBoolean("encrypted", false) && json.has("data") &&
                json.optString("kind") == FORMAT)
    }.getOrDefault(false)

    /** 加密导出：返回可直接写入文件的 JSON 文本。 */
    fun encrypt(
        items: List<BookmarkItem>,
        folders: List<BookmarkFolder>,
        password: String
    ): String? {
        val payload = JSONObject()
            .put("format", BookmarkJson.PLAIN_FORMAT)
            .put("version", 1)
            .put("exportedAt", System.currentTimeMillis())
            // 文件夹必须一起导出：只存条目会让层级在恢复后全部塌成根级，
            // 用户看到的就是「文件夹没了」。
            .put("folders", JSONArray().apply {
                folders.forEach { folder ->
                    put(
                        JSONObject()
                            .put("id", folder.id)
                            .put("title", folder.title)
                            .put("parentId", folder.parentFolderId ?: "")
                            .put("ordering", folder.ordering)
                    )
                }
            })
            .put("items", JSONArray().apply {
                items.sortedBy { it.createdAt }.forEach { item ->
                    put(
                        JSONObject()
                            .put("title", item.title)
                            .put("url", item.url)
                            .put("order", item.ordering)
                            .put("createdAt", item.createdAt)
                            // 归属必须留：恢复时要靠它把条目挂回文件夹。
                            .put("folderId", item.folderId ?: "")
                    )
                }
            })
            .toString()

        val cipher = ExportCrypto.encrypt(payload, password) ?: return null
        // 把密文原样嵌进去，只额外补 format 与 kind 供识别。
        val encryptedRoot = runCatching { JSONObject(cipher) }.getOrNull() ?: return null
        encryptedRoot.put("format", FORMAT)
        encryptedRoot.put("kind", BookmarkJson.PLAIN_FORMAT)
        return encryptedRoot.toString(2)
    }

    /** 解密结果：条目与文件夹都带上归属信息，恢复时才能还原层级。 */
    data class RestoredItem(val title: String, val url: String, val folderId: String?)

    data class RestoredFolder(
        val id: String,
        val title: String,
        val parentId: String?,
        val ordering: Int
    )

    data class Restored(
        val items: List<RestoredItem>,
        val folders: List<RestoredFolder>
    ) {
        /** 兼容旧调用（只要 title/url 对）。 */
        val pairs: List<Pair<String, String>> get() = items.map { it.title to it.url }
    }

    /** 解密并解析。密码错误 / 文件损坏都返回 null。 */
    fun decrypt(text: String, password: String): Restored? {
        val cipherText = runCatching { JSONObject(text.trimStart()) }.getOrNull() ?: return null
        if (!cipherText.optBoolean("encrypted", false)) return null
        // ExportCrypto 只认 encrypted/salt/iv/data 四个字段，format 与 kind 是额外元数据，
        // 传进去不会影响解密（它按 key 取值）。
        val plain = ExportCrypto.decrypt(cipherText.toString(), password) ?: return null
        val root = runCatching { JSONObject(plain) }.getOrNull() ?: return null

        val folderArray = root.optJSONArray("folders") ?: JSONArray()
        val folders = (0 until folderArray.length()).mapNotNull { index ->
            val obj = folderArray.optJSONObject(index) ?: return@mapNotNull null
            val id = obj.optString("id")
            val title = obj.optString("title")
            if (id.isBlank() || title.isBlank()) return@mapNotNull null
            RestoredFolder(
                id = id,
                title = title,
                parentId = obj.optString("parentId").takeIf { it.isNotBlank() },
                ordering = obj.optInt("ordering", 0)
            )
        }

        val array = root.optJSONArray("items") ?: JSONArray()
        val items = (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val url = obj.optString("url").trim()
            if (url.isBlank()) return@mapNotNull null
            RestoredItem(
                title = obj.optString("title").ifBlank { url },
                url = url,
                folderId = obj.optString("folderId").takeIf { it.isNotBlank() }
            )
        }
        return Restored(items, folders)
    }
}