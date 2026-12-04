// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.data

import com.sii.browser.core.privacy.SecretSession
import com.sii.browser.data.db.BookmarkDao
import com.sii.browser.data.db.BookmarkFolder
import com.sii.browser.data.db.BookmarkItem
import com.sii.browser.data.db.FolderItemCount
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * 书签仓库（包装 [BookmarkDao]，提供文件夹级联与排序逻辑）。
 */
class BookmarkRepository(private val dao: BookmarkDao) {

    fun itemsInFolder(folderId: String?): Flow<List<BookmarkItem>> = dao.itemsInFolder(folderId)

    fun childFolders(parentId: String?): Flow<List<BookmarkFolder>> = dao.childFolders(parentId)

    fun itemCounts(): Flow<List<FolderItemCount>> = dao.itemCounts()

    fun folderCounts(): Flow<List<FolderItemCount>> = dao.folderCounts()

    suspend fun allItemsOnce(): List<BookmarkItem> = dao.allItemsOnce()

    suspend fun allFoldersOnce(): List<BookmarkFolder> = dao.allFoldersOnce()

    /** 导入备份时按原 id 恢复文件夹。 */
    suspend fun insertFolderRaw(folder: BookmarkFolder) = dao.insertFolder(folder)

    suspend fun childFoldersOnce(parentId: String?): List<BookmarkFolder> =
        dao.childFoldersOnce(parentId)

    /** 同目录内上移/下移条目（重排 ordering 使顺序连续）。 */
    suspend fun moveItem(item: BookmarkItem, up: Boolean) {
        val list = dao.itemsInFolderOnce(item.folderId)
        val index = list.indexOfFirst { it.id == item.id }
        if (index < 0) return
        val target = if (up) index - 1 else index + 1
        if (target !in list.indices) return
        val reordered = list.toMutableList()
        reordered.add(target, reordered.removeAt(index))
        reordered.forEachIndexed { i, entry ->
            if (entry.ordering != i) dao.updateItem(entry.copy(ordering = i))
        }
    }

    suspend fun findItemByUrl(url: String): BookmarkItem? = dao.findItemByUrl(url)

    suspend fun addItem(url: String, title: String, folderId: String?): BookmarkItem {
        val now = System.currentTimeMillis()
        val order = (dao.maxItemOrdering(folderId) ?: 0) + 1
        val item = BookmarkItem(
            id = UUID.randomUUID().toString(),
            url = url,
            title = title,
            folderId = folderId,
            ordering = order,
            createdAt = now,
            updatedAt = now
        )
        dao.insertItem(item)
        return item
    }

    suspend fun addFolder(title: String, parentId: String?): BookmarkFolder {
        val now = System.currentTimeMillis()
        val order = (dao.maxFolderOrdering(parentId) ?: 0) + 1
        val folder = BookmarkFolder(
            id = UUID.randomUUID().toString(),
            title = title,
            parentFolderId = parentId,
            ordering = order,
            createdAt = now,
            updatedAt = now
        )
        dao.insertFolder(folder)
        return folder
    }

    /** 删除文件夹及其中条目与子文件夹。 */
    suspend fun deleteFolderCascade(folderId: String) {
        dao.deleteItemsInFolder(folderId)
        dao.childFoldersOnce(folderId).forEach { deleteFolderCascade(it.id) }
        dao.deleteFolder(folderId)
    }

    suspend fun deleteItem(id: String) = dao.deleteItem(id)

    suspend fun updateTitle(item: BookmarkItem, title: String) {
        dao.updateItem(item.copy(title = title, updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateItem(item: BookmarkItem, title: String, url: String, folderId: String?) {
        val order = if (item.folderId != folderId) {
            (dao.maxItemOrdering(folderId) ?: 0) + 1
        } else {
            item.ordering
        }
        dao.updateItem(
            item.copy(
                title = title,
                url = url,
                folderId = folderId,
                ordering = order,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun setPinned(item: BookmarkItem, pinned: Boolean) {
        dao.updateItem(
            item.copy(pinned = if (pinned) 1 else 0, updatedAt = System.currentTimeMillis())
        )
    }

    suspend fun markOpened(item: BookmarkItem) {
        dao.updateItem(item.copy(lastOpenedAt = System.currentTimeMillis()))
    }

    suspend fun moveItemToFolder(item: BookmarkItem, targetFolderId: String?) {
        val order = (dao.maxItemOrdering(targetFolderId) ?: 0) + 1
        dao.updateItem(
            item.copy(
                folderId = targetFolderId,
                ordering = order,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun moveFolderToFolder(folder: BookmarkFolder, targetParentId: String?) {
        val order = (dao.maxFolderOrdering(targetParentId) ?: 0) + 1
        dao.updateFolder(
            folder.copy(
                parentFolderId = targetParentId,
                ordering = order,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteItems(ids: List<String>) = dao.deleteItems(ids)

    /** 按当前展示顺序重排自定义排序值。 */
    suspend fun reorderItems(items: List<BookmarkItem>) {
        items.forEachIndexed { index, item ->
            if (item.ordering != index) dao.updateItem(item.copy(ordering = index))
        }
    }

    suspend fun renameFolder(folder: BookmarkFolder, title: String) {
        dao.updateFolder(
            folder.copy(title = title, updatedAt = System.currentTimeMillis())
        )
    }

    suspend fun findItemById(id: String): BookmarkItem? = dao.findItemById(id)

    suspend fun findFolderById(id: String): BookmarkFolder? = dao.findFolderById(id)

    // ---- 私密书签 ----
    //
    // 普通方法（上面全部）在 DAO 层就排除了 secret = 1，所以列表、建议、目录页、
    // 导出、备份、MCP、计数天然读不到私密条目。
    //
    // ★ 下面每个方法都以 [requireUnlocked] 开头 —— **门禁下沉到数据层**。
    //   上一版只把「列表渲染」挡在验证后，⋮ 菜单在锁定态仍可点，于是清空/导出都不用密码。
    //   现在即便 UI 忘了判断，读不到数据也删不掉数据。
    //
    // 例外：[makeSecret] 是从普通书签页发起的「写入 → 私密」，此时本来就没解锁，
    //   它不读取也不删除私密数据，所以不套门禁。这类单向写入必须在此显式注明。

    /** 私密数据的门禁。未解锁时读返回空、写直接不执行（fail-closed）。 */
    private fun requireUnlocked(tag: String): Boolean {
        val ok = SecretSession.isUnlocked()
        if (!ok) com.sii.browser.core.mcp.DiagLog.record("secret-guard", "blocked:$tag")
        return ok
    }

    fun secretItems(): Flow<List<BookmarkItem>> =
        if (requireUnlocked("items")) dao.secretItems() else kotlinx.coroutines.flow.flowOf(emptyList())

    suspend fun secretItemsOnce(): List<BookmarkItem> =
        if (requireUnlocked("itemsOnce")) dao.secretItemsOnce() else emptyList()

    suspend fun secretCount(): Int =
        if (requireUnlocked("count")) dao.secretCount() else 0

    /**
     * 只用于「提示语」的私密书签条数，**不过门禁**。
     *
     * 为什么必须绕过门禁：设置页、书签页都处于锁定态，走 [secretCount] 永远返回 0，
     * 于是「还有 N 条私密书签未导出」这条提示从来没弹出来过。
     *
     * 安全性：只暴露一个数字，不读标题也不读 URL。而「有没有开私密书签功能」
     * 本来就写在设置页上（有无密码、有无「忘记密码」项），这里不构成新的泄漏面。
     * 真正需要保护的内容仍然只有解锁后可见。
     */
    suspend fun secretCountForHint(): Int = dao.secretCount()

    /** 新增私密书签：不进文件夹树，按添加时间排。 */
    suspend fun addSecretItem(url: String, title: String): BookmarkItem? {
        if (!requireUnlocked("add")) return null
        val now = System.currentTimeMillis()
        val order = (dao.maxSecretOrdering() ?: 0) + 1
        val item = BookmarkItem(
            id = UUID.randomUUID().toString(),
            url = url,
            title = title,
            folderId = null,
            ordering = order,
            createdAt = now,
            updatedAt = now,
            secret = 1
        )
        dao.insertItem(item)
        return item
    }

    /**
     * 把普通书签 / 整个文件夹设为私密。
     *
     * **不加门禁**：这是从普通书签页发起的单向写入（普通 → 私密），
     * 调用时用户还没进入私密场景。它不读取、不删除任何私密数据。
     */
    suspend fun makeSecret(item: BookmarkItem) {
        val order = (dao.maxSecretOrdering() ?: 0) + 1
        dao.updateItem(
            item.copy(
                secret = 1,
                // 私密条目不进文件夹树：混进去会让文件夹数量对不上，也多一条泄漏线索。
                folderId = null,
                ordering = order,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    /**
     * 整个文件夹（含子文件夹）转私密，**保留文件夹层级**。
     *
     * 做法：整棵子树原地翻成 `secret = 1`，内部 `parent_folder_id` 原样保留，
     * 只把**根节点**的父级断开（变成私密根级文件夹）。
     *
     * 为什么只断根节点、不连父级一起翻：如果连父级也翻，父文件夹里的其它普通书签
     * 会被一起藏起来 —— 用户只想移走自己选的那一个，不能顺手拿走别人的内容。
     *
     * 反过来也不能不断开：私密文件夹挂在普通父级下，在普通树里会留下一个空壳入口。
     *
     * 不加门禁：从普通书签页发起的单向写入，不读也不删私密数据。
     *
     * @return 转过去的书签条数。
     */
    suspend fun makeSecretFolder(folderId: String): Int {
        val moved = markSubtreeSecret(folderId)
        // 断开与普通父级的连接，并把排序放到私密根级末尾。
        val folder = dao.findSecretFolderById(folderId)
        if (folder != null && folder.parentFolderId != null) {
            dao.updateFolder(
                folder.copy(
                    parentFolderId = null,
                    ordering = (dao.maxSecretFolderOrdering() ?: 0) + 1,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        return moved
    }

    /** 递归把文件夹与其中条目翻成私密。 */
    private suspend fun markSubtreeSecret(folderId: String): Int {
        var moved = 0
        var order = (dao.maxSecretOrdering() ?: 0)
        // 只动该层级的普通条目；已经是私密的不要重排（防止重复调用打乱顺序）。
        dao.itemsInFolderOnce(folderId).forEach { item ->
            order += 1
            dao.updateItem(
                item.copy(
                    secret = 1,
                    ordering = order,
                    updatedAt = System.currentTimeMillis()
                )
            )
            moved++
        }
        dao.markFolderSecret(folderId)
        // 递归处理子文件夹：先拿到普通子级列表，再逐个翻。
        dao.childFoldersOnce(folderId).forEach { child ->
            moved += markSubtreeSecret(child.id)
        }
        return moved
    }

    /** 私密 → 普通：条目回到普通书签根目录，方便在书签页继续整理。 */
    suspend fun moveSecretOut(item: BookmarkItem): Boolean {
        if (!requireUnlocked("moveOut")) return false
        val order = (dao.maxItemOrdering(null) ?: 0) + 1
        dao.updateItem(
            item.copy(
                secret = 0,
                folderId = null,
                ordering = order,
                updatedAt = System.currentTimeMillis()
            )
        )
        return true
    }

    // ---- 私密文件夹 ----

    /** 私密根级文件夹（`parentId = null`）或某私密文件夹的子文件夹。 */
    fun secretChildFolders(parentId: String?): Flow<List<BookmarkFolder>> =
        if (requireUnlocked("secretFolders")) dao.secretChildFolders(parentId)
        else kotlinx.coroutines.flow.flowOf(emptyList())

    suspend fun secretChildFoldersOnce(parentId: String?): List<BookmarkFolder> =
        if (requireUnlocked("secretFoldersOnce")) dao.secretChildFoldersOnce(parentId) else emptyList()

    suspend fun secretFoldersOnce(): List<BookmarkFolder> =
        if (requireUnlocked("secretFoldersAll")) dao.secretFoldersOnce() else emptyList()

    /** 某个私密文件夹里的条目流。 */
    fun secretItemsInFolder(folderId: String?): Flow<List<BookmarkItem>> =
        if (requireUnlocked("secretFolderItems")) dao.secretItemsInFolder(folderId)
        else kotlinx.coroutines.flow.flowOf(emptyList())

    suspend fun secretItemsInFolderOnce(folderId: String?): List<BookmarkItem> =
        if (requireUnlocked("secretFolderItemsOnce")) dao.secretItemsInFolderOnce(folderId)
        else emptyList()

    /** 在私密空间里新建文件夹（`parentId = null` 时是私密根级）。 */
    suspend fun addSecretFolder(title: String, parentId: String?): BookmarkFolder? {
        if (!requireUnlocked("addSecretFolder")) return null
        val now = System.currentTimeMillis()
        val order = (dao.secretChildFoldersOnce(parentId).maxOfOrNull { it.ordering } ?: 0) + 1
        val folder = BookmarkFolder(
            id = UUID.randomUUID().toString(),
            title = title,
            parentFolderId = parentId,
            ordering = order,
            createdAt = now,
            updatedAt = now,
            secret = 1
        )
        dao.insertFolder(folder)
        return folder
    }

    /** 在指定私密文件夹里新建书签（`folderId = null` 时是私密根级）。 */
    suspend fun addSecretItemInFolder(
        url: String,
        title: String,
        folderId: String?
    ): BookmarkItem? {
        if (!requireUnlocked("addInFolder")) return null
        val now = System.currentTimeMillis()
        val order = (dao.secretItemsInFolderOnce(folderId).maxOfOrNull { it.ordering } ?: 0) + 1
        val item = BookmarkItem(
            id = UUID.randomUUID().toString(),
            url = url,
            title = title,
            folderId = folderId,
            ordering = order,
            createdAt = now,
            updatedAt = now,
            secret = 1
        )
        dao.insertItem(item)
        return item
    }

    /**
     * 私密文件夹 → 普通，**保留内部层级**（用户明确要求「移出也保留」）。
     *
     * 只翻这一棵子树：根节点接到普通根级，子文件夹与条目结构原样不动。
     */
    suspend fun moveSecretFolderOut(folder: BookmarkFolder): Boolean {
        if (!requireUnlocked("folderOut")) return false
        // 先取快照再翻转：翻转之后这个 id 就不再属于「私密」，查不回来了。
        val root = dao.findSecretFolderById(folder.id) ?: return false
        unmarkSubtreeSecret(folder.id)
        dao.updateFolder(
            root.copy(
                parentFolderId = null,
                ordering = (dao.maxFolderOrdering(null) ?: 0) + 1,
                updatedAt = System.currentTimeMillis(),
                secret = 0
            )
        )
        return true
    }

    /** 递归把私密文件夹子树翻回普通。 */
    private suspend fun unmarkSubtreeSecret(folderId: String) {
        // 先取条目与子文件夹快照（都是 secret = 1），再翻标志位：
        // 顺序反了会导致后续查询查不到自己。
        val childItems = dao.secretItemsInFolderOnce(folderId)
        val children = dao.secretChildFoldersOnce(folderId)
        var order = (dao.maxItemOrdering(folderId) ?: 0)
        childItems.forEach { item ->
            order += 1
            dao.updateItem(
                item.copy(
                    secret = 0,
                    ordering = order,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        dao.unmarkFolderSecret(folderId)
        children.forEach { child ->
            unmarkSubtreeSecret(child.id)
        }
    }

    /**
     * 全部移出：条目 + 文件夹（含内部层级）一起翻回普通。
     *
     * 只移条目会留下空私密文件夹，用户下次进来看到一堆空文件夹，还以为数据没移干净。
     *
     * @return 移出的条目数。
     */
    suspend fun moveAllSecretOut(): Int {
        if (!requireUnlocked("moveAllOut")) return 0
        // 先处理根级文件夹：每个都连同子树一起翻，翻过的子树不用再单独处理。
        val rootFolders = dao.secretChildFoldersOnce(null)
        rootFolders.forEach { moveSecretFolderOut(it) }
        // 再处理直接挂在私密根级的条目。
        var moved = 0
        dao.secretItemsInFolderOnce(null).forEach { item ->
            if (moveSecretOut(item)) moved++
        }
        // 兜底：万一还有条目残留在已翻过的文件夹里（例如翻标志位中途失败），再扫一遍。
        dao.secretItemsOnce().forEach { item ->
            if (moveSecretOut(item)) moved++
        }
        // 最后清掉可能残留的空私密文件夹。
        dao.clearSecretFolders()
        return moved
    }

    /**
     * 恢复私密文件夹树 + 条目（**备份恢复与私密页加密导入共用**）。
     *
     * 为什么要抽成一处：这两条路径原先各写一份，其中一份漏了文件夹，
     * 结果「导出再导入，文件夹没了」。同一个语义必须只有一份实现。
     *
     * 顺序要求：
     * 1. 先建文件夹，父级优先（多轮推进，直到没有可建的）；
     * 2. 再写条目，按 URL 去重，挂在已存在的 folderId 下。
     *
     * @param folders 待恢复的文件夹（id/title/parentId）
     * @param items 待恢复的条目
     * @return 实际新增的条目数
     */
    suspend fun restoreSecretTree(
        folders: List<Triple<String, String, String?>>,
        items: List<Triple<String, String, String?>>
    ): Int {
        if (!requireUnlocked("restoreTree")) return 0

        val existingFolders = secretFoldersOnce().map { it.id }.toMutableSet()

        // 第一轮：按父级依赖排序建文件夹。
        var remaining = folders.filter { it.first !in existingFolders }
        var guard = 0
        while (remaining.isNotEmpty() && guard++ < 64) {
            val next = mutableListOf<Triple<String, String, String?>>()
            var progressed = false
            remaining.forEach { (id, title, parent) ->
                if (id.isBlank() || title.isBlank()) return@forEach
                if (id in existingFolders) return@forEach
                if (parent != null && parent !in existingFolders) {
                    next.add(Triple(id, title, parent))
                    return@forEach
                }
                val now = System.currentTimeMillis()
                runCatching {
                    dao.insertFolder(
                        BookmarkFolder(
                            id = id,
                            title = title,
                            parentFolderId = parent,
                            ordering = 0,
                            createdAt = now,
                            updatedAt = now,
                            secret = 1
                        )
                    )
                }
                existingFolders.add(id)
                progressed = true
            }
            // 父级不在备份里（例如父级仍是普通文件夹）：按私密根级落，避免死循环。
            if (!progressed) {
                next.forEach { (id, title, _) ->
                    val now = System.currentTimeMillis()
                    runCatching {
                        dao.insertFolder(
                            BookmarkFolder(
                                id = id,
                                title = title,
                                parentFolderId = null,
                                ordering = 0,
                                createdAt = now,
                                updatedAt = now,
                                secret = 1
                            )
                        )
                    }
                    existingFolders.add(id)
                }
                next.clear()
            }
            remaining = next
        }

        // 第二轮：写条目，按 URL 去重。
        val existingUrls = secretItemsOnce().map { it.url }.toHashSet()
        var added = 0
        items.forEach { (title, url, folderId) ->
            if (url.isBlank() || !existingUrls.add(url)) return@forEach
            val target = folderId?.takeIf { it in existingFolders }
            if (addSecretItemInFolder(url, title.ifBlank { url }, target) != null) added++
        }
        return added
    }

    suspend fun renameSecretFolder(folder: BookmarkFolder, title: String): Boolean {
        if (!requireUnlocked("renameSecretFolder")) return false
        dao.updateFolder(folder.copy(title = title, updatedAt = System.currentTimeMillis()))
        return true
    }

    suspend fun clearSecret(): Boolean {
        if (!requireUnlocked("clear")) return false
        dao.clearSecret()
        dao.clearSecretFolders()
        return true
    }

    /**
     * 「忘记密码」出口：不需要解锁就清空全部私密书签。
     *
     * 这看着像绕过了门禁，其实是唯一自洽的做法 —— 密码丢了就永远进不去，
     * 数据只能永久留在库里占地方。这里**只删除、不读取**，调用方在设置页
     * 明确告知「清空后无法恢复」，并在清空后一并作废密码，等于回到未开启状态。
     *
     * 之所以不放进 [clearSecret] 的默认路径：那个方法在私密页用，
     * 必须要求解锁，否则又变回「无密码清空」。
     */
    suspend fun resetSecretByForget(): Int {
        val count = dao.secretCount()
        dao.clearSecret()
        dao.clearSecretFolders()
        return count
    }

    suspend fun renameItem(item: BookmarkItem, title: String): Boolean {
        if (!requireUnlocked("rename")) return false
        dao.updateItem(item.copy(title = title, updatedAt = System.currentTimeMillis()))
        return true
    }

    /** 删除单条私密书签。 */
    suspend fun deleteSecretItem(item: BookmarkItem): Boolean {
        if (!requireUnlocked("delete")) return false
        if (item.secret != 1) return false
        dao.deleteItem(item.id)
        return true
    }
}