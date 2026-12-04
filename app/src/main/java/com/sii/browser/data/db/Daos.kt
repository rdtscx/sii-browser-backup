// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * 书签存取。
 *
 * **私密书签（`secret = 1`）在所有「普通」查询里都被 SQL 层排除**，不是靠调用方记得过滤。
 * 这样搜索建议、书签目录页、导出、MCP、计数等所有历史调用点都天然看不到私密条目，
 * 将来新增的代码只要走这里的普通方法也不可能泄漏。
 *
 * 需要读私密条目的地方只有 `SecretBookmarkFragment`，走下面显式命名的 `secret*` 方法。
 */
@Dao
interface BookmarkDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: BookmarkItem)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFolder(folder: BookmarkFolder)

    @Update
    suspend fun updateItem(item: BookmarkItem)

    @Update
    suspend fun updateFolder(folder: BookmarkFolder)

    @Query("DELETE FROM bookmark_items WHERE id = :id")
    suspend fun deleteItem(id: String)

    /** 删文件夹时只清其中的普通条目，私密条目不受影响。 */
    @Query("DELETE FROM bookmark_items WHERE folder_id = :folderId AND secret = 0")
    suspend fun deleteItemsInFolder(folderId: String)

    @Query("DELETE FROM bookmark_folders WHERE id = :id")
    suspend fun deleteFolder(id: String)

    @Query("DELETE FROM bookmark_folders WHERE parent_folder_id = :parentId")
    suspend fun deleteChildFolders(parentId: String)

    @Query(
        "SELECT * FROM bookmark_items WHERE " +
            "(folder_id = :folderId OR (folder_id IS NULL AND :folderId IS NULL)) " +
            "AND secret = 0 " +
            "ORDER BY ordering"
    )
    fun itemsInFolder(folderId: String?): Flow<List<BookmarkItem>>

    @Query(
        "SELECT * FROM bookmark_items WHERE " +
            "(folder_id = :folderId OR (folder_id IS NULL AND :folderId IS NULL)) " +
            "AND secret = 0 " +
            "ORDER BY ordering"
    )
    suspend fun itemsInFolderOnce(folderId: String?): List<BookmarkItem>

    @Query(
        "SELECT * FROM bookmark_folders WHERE " +
            "(parent_folder_id = :parentId OR (parent_folder_id IS NULL AND :parentId IS NULL)) " +
            "AND secret = 0 " +
            "ORDER BY ordering"
    )
    fun childFolders(parentId: String?): Flow<List<BookmarkFolder>>

    @Query("SELECT * FROM bookmark_items WHERE secret = 0 ORDER BY folder_id, ordering")
    suspend fun allItemsOnce(): List<BookmarkItem>

    @Query("SELECT * FROM bookmark_folders WHERE secret = 0 ORDER BY parent_folder_id, ordering")
    suspend fun allFoldersOnce(): List<BookmarkFolder>

    @Query(
        "SELECT * FROM bookmark_folders WHERE " +
            "(parent_folder_id = :parentId OR (parent_folder_id IS NULL AND :parentId IS NULL)) " +
            "AND secret = 0 " +
            "ORDER BY ordering"
    )
    suspend fun childFoldersOnce(parentId: String?): List<BookmarkFolder>

    /** 只认普通书签：私密条目里的同一 URL 不算「已收藏」。 */
    @Query("SELECT * FROM bookmark_items WHERE url = :url AND secret = 0 LIMIT 1")
    suspend fun findItemByUrl(url: String): BookmarkItem?

    @Query("SELECT * FROM bookmark_items WHERE id = :id LIMIT 1")
    suspend fun findItemById(id: String): BookmarkItem?

    @Query("SELECT * FROM bookmark_folders WHERE id = :id AND secret = 0 LIMIT 1")
    suspend fun findFolderById(id: String): BookmarkFolder?

    @Query("DELETE FROM bookmark_items WHERE id IN (:ids) AND secret = 0")
    suspend fun deleteItems(ids: List<String>)

    @Query(
        "SELECT folder_id, COUNT(*) AS count FROM bookmark_items " +
            "WHERE secret = 0 GROUP BY folder_id"
    )
    fun itemCounts(): Flow<List<FolderItemCount>>

    @Query(
        "SELECT parent_folder_id AS folder_id, COUNT(*) AS count FROM bookmark_folders " +
            "WHERE secret = 0 GROUP BY parent_folder_id"
    )
    fun folderCounts(): Flow<List<FolderItemCount>>

    @Query(
        "SELECT MAX(ordering) FROM bookmark_items WHERE " +
            "(folder_id = :folderId OR (folder_id IS NULL AND :folderId IS NULL)) " +
            "AND secret = 0"
    )
    suspend fun maxItemOrdering(folderId: String?): Int?

    @Query(
        "SELECT MAX(ordering) FROM bookmark_folders WHERE " +
            "(parent_folder_id = :parentId OR (parent_folder_id IS NULL AND :parentId IS NULL)) " +
            "AND secret = 0"
    )
    suspend fun maxFolderOrdering(parentId: String?): Int?

    // ---- 私密书签专用（唯一能读到 secret = 1 的入口） ----

    /** 私密条目按添加时间倒序（最新在前），不进文件夹树。 */
    @Query("SELECT * FROM bookmark_items WHERE secret = 1 ORDER BY created_at DESC")
    fun secretItems(): Flow<List<BookmarkItem>>

    @Query("SELECT * FROM bookmark_items WHERE secret = 1 ORDER BY created_at DESC")
    suspend fun secretItemsOnce(): List<BookmarkItem>

    @Query("SELECT COUNT(*) FROM bookmark_items WHERE secret = 1")
    suspend fun secretCount(): Int

    @Query("SELECT MAX(ordering) FROM bookmark_items WHERE secret = 1")
    suspend fun maxSecretOrdering(): Int?

    /** 清空私密书签（只在私密页「清空」时调用）。 */
    @Query("DELETE FROM bookmark_items WHERE secret = 1")
    suspend fun clearSecret()

    // ---- 私密文件夹（同样只允许私密页/门禁后调用） ----

    /** 私密文件夹的根级子文件夹。 */
    @Query(
        "SELECT * FROM bookmark_folders WHERE " +
            "(parent_folder_id = :parentId OR (parent_folder_id IS NULL AND :parentId IS NULL)) " +
            "AND secret = 1 ORDER BY ordering"
    )
    fun secretChildFolders(parentId: String?): Flow<List<BookmarkFolder>>

    @Query(
        "SELECT * FROM bookmark_folders WHERE " +
            "(parent_folder_id = :parentId OR (parent_folder_id IS NULL AND :parentId IS NULL)) " +
            "AND secret = 1 ORDER BY ordering"
    )
    suspend fun secretChildFoldersOnce(parentId: String?): List<BookmarkFolder>

    @Query("SELECT * FROM bookmark_folders WHERE secret = 1")
    suspend fun secretFoldersOnce(): List<BookmarkFolder>

    @Query("SELECT * FROM bookmark_folders WHERE id = :id AND secret = 1 LIMIT 1")
    suspend fun findSecretFolderById(id: String): BookmarkFolder?

    /** 某个私密文件夹里的私密条目。 */
    @Query(
        "SELECT * FROM bookmark_items WHERE " +
            "(folder_id = :folderId OR (folder_id IS NULL AND :folderId IS NULL)) " +
            "AND secret = 1 ORDER BY ordering"
    )
    fun secretItemsInFolder(folderId: String?): Flow<List<BookmarkItem>>

    @Query(
        "SELECT * FROM bookmark_items WHERE " +
            "(folder_id = :folderId OR (folder_id IS NULL AND :folderId IS NULL)) " +
            "AND secret = 1 ORDER BY ordering"
    )
    suspend fun secretItemsInFolderOnce(folderId: String?): List<BookmarkItem>

    @Query("SELECT MAX(ordering) FROM bookmark_folders WHERE secret = 1")
    suspend fun maxSecretFolderOrdering(): Int?

    @Query("UPDATE bookmark_folders SET secret = 1 WHERE id = :id")
    suspend fun markFolderSecret(id: String)

    @Query("UPDATE bookmark_folders SET secret = 0 WHERE id = :id")
    suspend fun unmarkFolderSecret(id: String)

    @Query("DELETE FROM bookmark_folders WHERE secret = 1")
    suspend fun clearSecretFolders()
}

/**
 * 历史存取。
 */
@Dao
interface HistoryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: HistoryItem)

    @Update
    suspend fun update(item: HistoryItem)

    @Query("SELECT * FROM history WHERE url = :url LIMIT 1")
    suspend fun findByUrl(url: String): HistoryItem?

    @Query("SELECT * FROM history ORDER BY updated_at DESC LIMIT :limit")
    fun recent(limit: Int): Flow<List<HistoryItem>>

    @Query(
        "SELECT * FROM history WHERE url LIKE '%' || :query || '%' " +
            "OR title LIKE '%' || :query || '%' ORDER BY updated_at DESC LIMIT :limit"
    )
    suspend fun search(query: String, limit: Int): List<HistoryItem>

    @Query("DELETE FROM history WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM history")
    suspend fun clearAll()
}