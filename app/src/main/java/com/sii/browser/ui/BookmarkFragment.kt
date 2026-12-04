// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.sii.browser.R
import com.sii.browser.core.privacy.SecretGuard
import com.sii.browser.core.privacy.SecretSession
import com.sii.browser.data.SiteIconCache
import com.sii.browser.data.db.BookmarkFolder
import com.sii.browser.data.db.BookmarkItem
import com.sii.browser.data.db.FolderItemCount
import com.sii.browser.di.AppServices
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 书签列表：文件夹浏览、排序/大小/图标样式、置顶、编辑模式、长按菜单与拖动排序。
 * 页面结构与 index.html 的 bmView 对齐，⋮ 菜单使用可展开的二级选项。
 */
class BookmarkFragment : Fragment() {

    private lateinit var listContainer: LinearLayout
    private lateinit var editBar: LinearLayout

    private val importLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) applyImport(uri) }

    private var currentItems: List<BookmarkItem> = emptyList()
    private var currentFolders: List<BookmarkFolder> = emptyList()
    private var itemCounts: List<FolderItemCount> = emptyList()
    private var folderCounts: List<FolderItemCount> = emptyList()

    private var sortMode = "az"
    private var sizeMode = "md"
    private var iconMode = "initial"
    private var editMode = false
    private val selectedIds = mutableSetOf<String>()

    private var folderId: String? = null
    private var observeJob: kotlinx.coroutines.Job? = null
    private val repository get() = AppServices.bookmarkRepository

    override fun onDestroyView() {
        if (::listContainer.isInitialized) listContainer.removeAllViews()
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ARG_FOLDER, folderId)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = LinearLayout(requireContext()).apply {
        folderId = arguments?.getString(ARG_FOLDER)
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(requireContext().getColor(R.color.bg_page))

        addView(
            PageHeader.build(requireContext(), getString(R.string.menu_bookmarks), onBack = {
                if (editMode) {
                    editMode = false
                    selectedIds.clear()
                    render()
                } else {
                    closePage()
                }
            }, onMenu = { anchor -> showMenu(anchor) },
                onMenuLongPress = { if (AppServices.settings.secretHideEntry()) openSecretPageFromGesture() })
        )
        addView(View(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(requireContext().getColor(R.color.divider))
        })

        editBar = buildEditBar()
        addView(editBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        listContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(20))
        }
        addView(
            CardList.scroll(requireContext(), listContainer),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        sortMode = AppServices.settings.bookmarkSort()
        sizeMode = AppServices.settings.bookmarkSize()
        iconMode = AppServices.settings.bookmarkIcon()
        folderId = savedInstanceState?.getString(ARG_FOLDER) ?: arguments?.getString(ARG_FOLDER)
        // 从「书签」入口重新进入时，恢复上次停留的文件夹（用户要求的「回到上一次打开的文件夹」）。
        // 只在没有显式指定文件夹（即从菜单进入）且没有保存实例时恢复。
        if (folderId == null && savedInstanceState == null) {
            folderId = AppServices.bookmarkFolderId
        }

        // ★ 返回回调必须在任何 return 之前注册。
        // 旧代码把「folderId 为 null 就 return」写在注册之前，导致从书签根目录进入时
        // 回调根本没注册，返回键落到 BrowserFragment 的全局回调 → 直接退出书签页。
        // 这就是「有时返回上一级、有时直接回主页」的根因：取决于进入时是否停在文件夹里。
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // 统一规则：还有上一级就上一级；已在书签根目录才关闭书签页。
                    if (folderId != null) {
                        goUpLevel()
                    } else {
                        closePage()
                    }
                }
            }
        )

        startObserve()
        // 校验记录的文件夹是否还存在（可能已被删除），不存在则回到根目录。
        folderId?.let { folder ->
            viewLifecycleOwner.lifecycleScope.launch {
                val exists = repository.findFolderById(folder) != null
                if (!exists && isAdded) applyFolder(null)
            }
        }
    }

    /** 在页面内切换层级：整页只占一个回退栈条目，返回键不会直接退回浏览器。 */
    private fun applyFolder(id: String?) {
        folderId = id
        AppServices.bookmarkFolderId = id
        if (editMode) {
            editMode = false
            selectedIds.clear()
        }
        startObserve()
        if (::listContainer.isInitialized) {
            listContainer.alpha = 0f
            listContainer.animate().alpha(1f).setDuration(140).start()
        }
    }

    /** 上一级：当前文件夹的父文件夹，顶级文件夹回到书签根目录。 */
    private fun goUpLevel() {
        val current = folderId ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val parent = repository.findFolderById(current)?.parentFolderId
            if (isAdded) applyFolder(parent)
        }
    }

    private fun startObserve() {
        observeJob?.cancel()
        observeJob = viewLifecycleOwner.lifecycleScope.launch {
            combine(
                repository.itemsInFolder(folderId),
                repository.childFolders(folderId),
                repository.itemCounts(),
                repository.folderCounts()
            ) { items, folders, counts, fcounts ->
                currentItems = items
                currentFolders = folders
                itemCounts = counts
                folderCounts = fcounts
                render()
            }.collect { }
        }
    }

    /**
     * 关闭书签页，回到打开前的网站或主页。
     *
     * 记录当前停留的文件夹（用户要求「重新打开书签回到上次的文件夹」），
     * 然后**只**弹出书签页自己的回退栈条目；匹配不到就什么都不做，
     * 避免 fallback 的 popBackStack() 误弹出别的页面。
     */
    private fun closePage() {
        AppServices.bookmarkFolderId = folderId
        val fm = parentFragmentManager
        if (!fm.popBackStackImmediate(BACK_STACK, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)) {
            // 书签页总是带 BACK_STACK tag 入栈，正常不会走到这里。
            // 万一不匹配，宁可不处理也不要乱 pop。
            com.sii.browser.core.mcp.DiagLog.record("bookmark-close-page", "back stack not matched")
        }
    }

    // ---- 列表 ----

    private fun render() {
        listContainer.removeAllViews()
        editBar.visibility = if (editMode) View.VISIBLE else View.GONE
        if (folderId != null) listContainer.addView(upRow())

        val folders = sortedFolders()
        val items = sortedItems()
        if (folders.isEmpty() && items.isEmpty()) {
            listContainer.addView(TextView(requireContext()).apply {
                text = getString(R.string.bookmarks_empty)
                setTextSize(13f)
                setTextColor(requireContext().getColor(R.color.text_secondary))
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(60), dp(8), dp(8))
            })
            return
        }
        val itemRows = mutableListOf<View>()
        folders.forEach { listContainer.addView(folderRow(it)) }
        items.forEach { listContainer.addView(itemRow(it, items, itemRows)) }
    }

    private fun sortedFolders(): List<BookmarkFolder> = when (sortMode) {
        "az" -> currentFolders.sortedBy { it.title.lowercase() }
        "za" -> currentFolders.sortedByDescending { it.title.lowercase() }
        else -> currentFolders
    }

    private fun sortedItems(): List<BookmarkItem> {
        val pinnedFirst = Comparator<BookmarkItem> { a, b ->
            (a.pinned == 0).compareTo(b.pinned == 0)
        }
        val comparator = when (sortMode) {
            "za" -> pinnedFirst.thenByDescending { it.title.lowercase() }
            "recent" -> pinnedFirst
                .thenByDescending { it.lastOpenedAt }
                .thenByDescending { it.updatedAt }
            "manual" -> pinnedFirst
            else -> pinnedFirst.thenBy { it.title.lowercase() }
        }
        return currentItems.sortedWith(comparator)
    }

    private fun upRow(): View = cardRow().apply {
        addView(android.widget.ImageView(requireContext()).apply {
            setImageResource(R.drawable.ic_back)
            imageTintList = android.content.res.ColorStateList.valueOf(
                requireContext().getColor(R.color.text_secondary)
            )
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(32), iconSize()).apply {
                marginEnd = dp(8)
            }
        })
        addView(TextView(requireContext()).apply {
            text = getString(R.string.bookmark_up)
            setTextSize(17f)
            setTextColor(requireContext().getColor(R.color.text_primary))
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL
            )
            letterSpacing = 0.01f
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        setOnClickListener { goUpLevel() }
    }

    private fun folderRow(folder: BookmarkFolder): View = cardRow().apply {
        if (editMode) addView(selectionCircle(folder.id in selectedIds))
        addView(folderIcon())
        val column = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(requireContext()).apply {
                text = folder.title
                setTextSize(titleSize())
                setTextColor(requireContext().getColor(R.color.text_primary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(TextView(requireContext()).apply {
                val count = (itemCounts.firstOrNull { it.folderId == folder.id }?.count ?: 0) +
                    (folderCounts.firstOrNull { it.folderId == folder.id }?.count ?: 0)
                text = if (count == 0) getString(R.string.bookmark_folder_empty)
                else getString(R.string.bookmark_items_unit, count)
                setTextSize(subSize())
                setTextColor(requireContext().getColor(R.color.text_secondary))
                setPadding(0, dp(3), 0, 0)
            })
        }
        addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        setOnClickListener {
            if (editMode) {
                toggleSelection(folder.id)
            } else {
                applyFolder(folder.id)
            }
        }
        if (!editMode) {
            setOnLongClickListener {
                showFolderContext(folder, this)
                true
            }
        }
    }

    private fun itemRow(
        item: BookmarkItem,
        displayedItems: List<BookmarkItem>,
        itemRows: MutableList<View>
    ): View {
        val row = cardRow()
        if (editMode) row.addView(selectionCircle(item.id in selectedIds))
        itemIcon(item)?.let { row.addView(it) }
        val column = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(requireContext()).apply {
                text = item.title.ifEmpty { item.url }
                setTextSize(titleSize())
                setTextColor(requireContext().getColor(R.color.text_primary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(TextView(requireContext()).apply {
                text = hostOf(item.url).ifEmpty { item.url }
                setTextSize(subSize())
                setTextColor(requireContext().getColor(R.color.text_secondary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val handle = TextView(requireContext()).apply {
            text = "☰"
            setTextSize(17f)
            setTextColor(requireContext().getColor(R.color.text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(34), iconSize())
            if (!editMode) setOnTouchListener(bookmarkDragListener(item, row, displayedItems, itemRows))
        }
        row.addView(handle)
        itemRows.add(row)

        row.setOnClickListener {
            if (editMode) {
                toggleSelection(item.id)
            } else {
                openBookmark(item)
            }
        }
        if (!editMode) {
            row.setOnLongClickListener {
                showItemContext(item, row)
                true
            }
        }
        return row
    }

    private fun cardRow(): LinearLayout = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipToOutline = true
        setPadding(dp(14), rowPadding(), dp(10), rowPadding())
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
        CardList.stylePageCard(this)
    }

    private fun selectionCircle(selected: Boolean): View = View(requireContext()).apply {
        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (selected) {
                setColor(ThemeAccent.color(requireContext()))
            } else {
                setStroke(dp(2), requireContext().getColor(R.color.line))
            }
        }
    }

    private fun folderIcon(): View = ImageView(requireContext()).apply {
        setImageResource(R.drawable.ic_folder)
        layoutParams = LinearLayout.LayoutParams(iconSize(), iconSize()).apply {
            marginEnd = dp(12)
        }
    }

    private fun itemIcon(item: BookmarkItem): View? {
        if (iconMode == "none") return null
        val size = iconSize()
        val holder = FrameLayout(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(colorOf(item.url))
            }
            clipToOutline = true
        }
        val letter = TextView(requireContext()).apply {
            text = (item.title.ifEmpty { item.url }).take(1).uppercase()
            setTextSize(if (sizeMode == "lg") 20f else 16f)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        holder.addView(letter)
        if (iconMode == "favicon") {
            val host = hostOf(item.url)
            if (host.isNotEmpty()) {
                val cached = SiteIconCache.cached(requireContext(), host)
                if (cached != null) {
                    showFavicon(holder, cached)
                } else {
                    SiteIconCache.load(requireContext(), host) { bitmap ->
                        view?.post {
                            if (bitmap != null && holder.parent != null) showFavicon(holder, bitmap)
                        }
                    }
                }
            }
        }
        return holder
    }

    private fun showFavicon(holder: FrameLayout, bitmap: Bitmap) {
        holder.removeAllViews()
        holder.addView(ImageView(requireContext()).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        })
    }

    private fun rowPadding(): Int = when (sizeMode) {
        "lg" -> dp(16)
        "sm" -> dp(9)
        else -> dp(13)
    }

    private fun iconSize(): Int = when (sizeMode) {
        "lg" -> dp(46)
        "sm" -> dp(30)
        else -> dp(38)
    }

    private fun titleSize(): Float = when (sizeMode) {
        "lg" -> 15f
        "sm" -> 13f
        else -> 14f
    }

    private fun subSize(): Float = if (sizeMode == "sm") 11f else 12f

    // ---- 菜单 ----

    private fun showMenu(anchor: View) {
        val entries = mutableListOf<Any>(
            MenuPopup.Item(
                getString(if (editMode) R.string.bookmark_done else R.string.bookmark_edit)
            ) {
                editMode = !editMode
                selectedIds.clear()
                render()
            },
            MenuPopup.Group(
                getString(R.string.bookmark_sort),
                listOf(
                    sortOption(R.string.bookmark_sort_az, "az"),
                    sortOption(R.string.bookmark_sort_za, "za"),
                    sortOption(R.string.bookmark_sort_recent, "recent"),
                    sortOption(R.string.bookmark_sort_manual, "manual")
                )
            ),
            MenuPopup.Group(
                getString(R.string.bookmark_size),
                listOf(
                    sizeOption(R.string.bookmark_size_lg, "lg"),
                    sizeOption(R.string.bookmark_size_md, "md"),
                    sizeOption(R.string.bookmark_size_sm, "sm")
                )
            ),
            MenuPopup.Group(
                getString(R.string.bookmark_icon),
                listOf(
                    iconOption(R.string.bookmark_icon_initial, "initial"),
                    iconOption(R.string.bookmark_icon_favicon, "favicon"),
                    iconOption(R.string.bookmark_icon_none, "none")
                )
            ),
            MenuPopup.Item(getString(R.string.bookmark_new)) { showNewItemDialog() },
            MenuPopup.Item(getString(R.string.new_folder)) { showNewFolderDialog() },
            MenuPopup.Item(getString(R.string.bookmark_import)) {
                importLauncher.launch(
                    arrayOf("text/html", "application/json", "text/plain", "*/*")
                )
            },
            MenuPopup.Item(getString(R.string.bookmark_export)) { showExportChooser() }
        )
        // 隐藏入口时菜单里不出现「私密书签」，只能长按 ⋮ 进入。
        // 这样别人翻菜单看不到任何与私密书签有关的痕迹。
        if (!AppServices.settings.secretHideEntry()) {
            entries.add(MenuPopup.Item(getString(R.string.menu_secret_bookmarks)) { openSecretPage() })
        } else if (SecretGuard.hasProtection() && !AppServices.settings.secretHideHintShown()) {
            // 只提示一次：入口藏起来后如果没人告诉用户怎么进，等于把自己也锁在外面。
            AppServices.settings.setSecretHideHintShown(true)
            entries.add(
                MenuPopup.Header(getString(R.string.secret_hide_entry_hint))
            )
        }
        MenuPopup.show(anchor, entries)
    }

    /**
     * 长按 ⋮ 进入私密书签（隐藏入口时的唯一手势）。
     *
     * 验证一次就够：验证通过后立刻 `SecretSession.unlock()`，
     * 这样 [SecretBookmarkFragment] 进页时看到已解锁，不会再弹第二次。
     * 之前只调 `ensure()` 不改会话状态，于是「手势验证一次 + 进页再验证一次」，
     * 用户要连续解两遍锁。
     */
    private fun openSecretPageFromGesture() {
        if (!SecretGuard.hasProtection()) {
            openSecretPage()
            return
        }
        SecretGuard.ensurePasswordConfigured(this) {
            if (!isAdded || view == null) return@ensurePasswordConfigured
            SecretGuard.ensure(this, R.string.secret_lock_title) { ok ->
                if (!isAdded || view == null) return@ensure
                if (!ok) return@ensure
                // 关键：把这次验证结果转成「已解锁」，避免私密页再问一遍。
                SecretSession.unlock()
                openSecretPage()
            }
        }
    }

    private fun sortOption(labelRes: Int, value: String) = MenuPopup.Item(
        getString(labelRes),
        sortMode == value
    ) {
        sortMode = value
        AppServices.settings.setBookmarkSort(value)
        render()
    }

    private fun sizeOption(labelRes: Int, value: String) = MenuPopup.Item(
        getString(labelRes),
        sizeMode == value
    ) {
        sizeMode = value
        AppServices.settings.setBookmarkSize(value)
        render()
    }

    private fun iconOption(labelRes: Int, value: String) = MenuPopup.Item(
        getString(labelRes),
        iconMode == value
    ) {
        iconMode = value
        AppServices.settings.setBookmarkIcon(value)
        render()
    }

    private fun showItemContext(item: BookmarkItem, anchor: View) {
        MenuPopup.show(
            anchor,
            listOf(
                MenuPopup.Item(
                    getString(if (item.pinned == 1) R.string.bookmark_unpin else R.string.bookmark_pin)
                ) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.setPinned(item, item.pinned == 0)
                    }
                },
                MenuPopup.Item(getString(R.string.bookmark_add_home)) { addToHome(item) },
                MenuPopup.Item(getString(R.string.menu_copy_link)) { copyLink(item.url) },
                MenuPopup.Item(getString(R.string.secret_set)) {
                    requireSecretPassword {
                        viewLifecycleOwner.lifecycleScope.launch {
                            repository.makeSecret(item)
                            toast(R.string.secret_set_done)
                        }
                    }
                },
                MenuPopup.Item(getString(R.string.bookmark_edit_one)) { showEditItemDialog(item) },
                MenuPopup.Item(getString(R.string.delete)) {
                    confirmDelete(getString(R.string.delete)) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            repository.deleteItem(item.id)
                        }
                    }
                }
            )
        )
    }

    /**
     * 「设为私密」的前置检查：没有密码就先建一个。
     *
     * 为什么非要拦：私密书签的保护完全来自密码，没密码时数据只是加了个 `secret = 1`
     * 标记，谁打开私密页都能直接看到 —— 这正是上一版被判为「低级错误」的情形。
     * 所以把书签转成私密这个动作本身，必须保证保护已经就位。
     */
    private fun requireSecretPassword(onReady: () -> Unit) {
        if (SecretGuard.hasPassword()) {
            onReady()
            return
        }
        SecretGuard.promptSetPassword(this, R.string.secret_password_set) { ok ->
            if (!isAdded || view == null) return@promptSetPassword
            if (ok) onReady()
        }
    }

    private fun showFolderContext(folder: BookmarkFolder, anchor: View) {
        MenuPopup.show(
            anchor,
            listOf(
                MenuPopup.Item(getString(R.string.bookmark_edit_one)) { showRenameFolderDialog(folder) },
                MenuPopup.Item(getString(R.string.secret_set_folder)) {
                    makeFolderSecret(folder)
                },
                MenuPopup.Item(getString(R.string.delete)) {
                    confirmDelete(getString(R.string.delete)) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            repository.deleteFolderCascade(folder.id)
                        }
                    }
                }
            )
        )
    }

    /**
     * 整个文件夹（含子文件夹）转私密。
     *
     * 先算清条数再让用户确认：这个动作会删掉文件夹本身，不能说做就做。
     */
    private fun makeFolderSecret(folder: BookmarkFolder) {
        requireSecretPassword {
            viewLifecycleOwner.lifecycleScope.launch {
                val allFolders = repository.allFoldersOnce()
                val allItems = repository.allItemsOnce()
                val folderIds = folderSubtreeIds(allFolders, folder.id)
                val count = allItems.count { it.folderId in folderIds }
                if (count == 0) {
                    toast(R.string.secret_folder_empty)
                    return@launch
                }
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.secret_set_folder)
                    .setMessage(getString(R.string.secret_set_folder_confirm, count))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            val moved = repository.makeSecretFolder(folder.id)
                            toast(getString(R.string.secret_set_folder_done, moved))
                            render()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** 文件夹自身 + 所有后代的 id。 */
    private fun folderSubtreeIds(
        folders: List<BookmarkFolder>,
        rootId: String
    ): Set<String> {
        val out = mutableSetOf(rootId)
        var added = true
        while (added) {
            added = false
            folders.forEach { f ->
                val parent = f.parentFolderId ?: return@forEach
                if (parent in out && out.add(f.id)) added = true
            }
        }
        return out
    }

    /** 编辑模式批量转私密：可同时选书签与文件夹。 */
    private fun secretSelected() {
        val items = selectedItems()
        val folders = selectedFolders()
        if (items.isEmpty() && folders.isEmpty()) {
            toast(R.string.bookmark_select_hint)
            return
        }
        requireSecretPassword {
            val label = if (folders.isEmpty()) {
                getString(R.string.secret_set_selected_confirm, items.size)
            } else {
                getString(R.string.secret_set_selected_folder_confirm, items.size, folders.size)
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.secret_set)
                .setMessage(label)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        items.forEach { repository.makeSecret(it) }
                        folders.forEach { repository.makeSecretFolder(it.id) }
                        editMode = false
                        selectedIds.clear()
                        toast(R.string.secret_set_done)
                        render()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    // ---- 编辑模式 ----

    private fun buildEditBar(): LinearLayout = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(6), dp(14), dp(6))
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        addView(editButton(R.string.bookmark_move) { moveSelected() },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        addView(editButton(R.string.secret_set) { secretSelected() },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        addView(editButton(R.string.delete) { deleteSelected() },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        addView(editButton(R.string.bookmark_done) {
            editMode = false
            selectedIds.clear()
            render()
        }, LinearLayout.LayoutParams(0, dp(38), 1f))
    }

    private fun editButton(labelRes: Int, onClick: () -> Unit): TextView = TextView(requireContext()).apply {
        text = getString(labelRes)
        setTextSize(13f)
        setTextColor(ThemeAccent.color(requireContext()))
        gravity = Gravity.CENTER
        setBackgroundResource(R.drawable.bg_card)
        setOnClickListener { onClick() }
    }

    private fun toggleSelection(id: String) {
        if (!selectedIds.add(id)) selectedIds.remove(id)
        render()
    }

    private fun selectedItems(): List<BookmarkItem> = currentItems.filter { it.id in selectedIds }
    private fun selectedFolders(): List<BookmarkFolder> = currentFolders.filter { it.id in selectedIds }

    private fun moveSelected() {
        val items = selectedItems()
        val folders = selectedFolders()
        if (items.isEmpty() && folders.isEmpty()) {
            toast(R.string.bookmark_select_hint)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val allFolders = repository.allFoldersOnce()
            val choices = folderChoices(allFolders)
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.bookmark_move_to)
                .setItems(choices.map { it.first }.toTypedArray()) { _, which ->
                    val target = choices[which].second
                    if (folders.any { folder ->
                            target != null &&
                                (target == folder.id || isDescendant(allFolders, folder.id, target))
                        }
                    ) {
                        toast(R.string.bookmark_move_invalid)
                        return@setItems
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        items.forEach { repository.moveItemToFolder(it, target) }
                        folders.forEach { repository.moveFolderToFolder(it, target) }
                        editMode = false
                        selectedIds.clear()
                        render()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun deleteSelected() {
        val items = selectedItems()
        val folders = selectedFolders()
        if (items.isEmpty() && folders.isEmpty()) {
            toast(R.string.bookmark_select_hint)
            return
        }
        confirmDelete(getString(R.string.delete)) {
            viewLifecycleOwner.lifecycleScope.launch {
                if (items.isNotEmpty()) repository.deleteItems(items.map { it.id })
                folders.forEach { repository.deleteFolderCascade(it.id) }
                editMode = false
                selectedIds.clear()
                render()
            }
        }
    }

    private fun folderChoices(folders: List<BookmarkFolder>): List<Pair<String, String?>> {
        val byParent = folders.groupBy { it.parentFolderId }
        val out = mutableListOf<Pair<String, String?>>(getString(R.string.bookmark_root) to null)
        fun walk(parentId: String?, depth: Int) {
            byParent[parentId].orEmpty().sortedBy { it.ordering }.forEach { folder ->
                out.add("${"　".repeat(depth)}${folder.title}" to folder.id)
                walk(folder.id, depth + 1)
            }
        }
        walk(null, 0)
        return out
    }

    private fun isDescendant(
        folders: List<BookmarkFolder>,
        ancestorId: String,
        targetId: String
    ): Boolean {
        var current = folders.firstOrNull { it.id == targetId }
        while (current != null) {
            if (current.id == ancestorId) return true
            current = folders.firstOrNull { it.id == current?.parentFolderId }
        }
        return false
    }

    // ---- 打开与编辑 ----

    private fun openBookmark(item: BookmarkItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            repository.markOpened(item)
        }
        // 书签用新标签页打开，不打断当前页面。
        AppServices.pendingOpenUrl = item.url
        AppServices.pendingOpenUrlNewTab = true
        // 书签可能位于多级文件夹中，必须退回浏览器根页面，而不是只退一级文件夹。
        parentFragmentManager.popBackStack(
            null,
            androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE
        )
    }

    private fun openSecretPage() {
        // 先进私密页再退回来时留在书签页：两页各自入栈，返回键自然回到这里。
        AppServices.bookmarkFolderId = folderId
        NavAnim.apply(parentFragmentManager.beginTransaction())
            .replace(R.id.shell_root, SecretBookmarkFragment())
            .addToBackStack(SecretBookmarkFragment.BACK_STACK)
            .commit()
    }

    private fun addToHome(item: BookmarkItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            AppServices.favoriteRepository.add(item.url, item.title)
            toast(getString(R.string.bookmark_added))
        }
    }

    private fun copyLink(url: String) {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(null, url))
        toast(R.string.link_copied)
    }

    private fun showEditItemDialog(item: BookmarkItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            val folders = repository.allFoldersOnce()
            val choices = folderChoices(folders)
            var selectedFolderId = item.folderId
            var selectedLabel = choices.firstOrNull { it.second == selectedFolderId }?.first
                ?: getString(R.string.bookmark_root)

            val nameInput = EditText(requireContext()).apply { setText(item.title) }
            val urlInput = EditText(requireContext()).apply { setText(item.url) }
            val location = TextView(requireContext()).apply {
                text = "$selectedLabel  ›"
                setTextSize(14f)
                setTextColor(requireContext().getColor(R.color.text_primary))
                setPadding(dp(4), dp(12), dp(4), dp(12))
            }
            location.setOnClickListener {
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.bookmark_location)
                    .setSingleChoiceItems(
                        choices.map { it.first }.toTypedArray(),
                        choices.indexOfFirst { it.second == selectedFolderId }.coerceAtLeast(0)
                    ) { dialog, which ->
                        selectedFolderId = choices[which].second
                        selectedLabel = choices[which].first
                        location.text = "$selectedLabel  ›"
                        dialog.dismiss()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            val box = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(nameInput)
                addView(urlInput)
                addView(TextView(requireContext()).apply {
                    text = getString(R.string.bookmark_location)
                    setTextSize(12f)
                    setTextColor(requireContext().getColor(R.color.text_secondary))
                    setPadding(dp(4), dp(10), 0, 0)
                })
                addView(location)
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.bookmark_edit_one)
                .setView(box)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val title = nameInput.text.toString().trim().ifEmpty { item.title }
                    val url = urlInput.text.toString().trim().ifEmpty { item.url }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.updateItem(item, title, url, selectedFolderId)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showRenameFolderDialog(folder: BookmarkFolder) {
        val input = EditText(requireContext()).apply { setText(folder.title) }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.bookmark_edit_one)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val title = input.text.toString().trim()
                if (title.isNotEmpty()) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.renameFolder(folder, title)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 新建书签：手填名称与网址，可选目标文件夹（默认当前所在文件夹）。
     *
     * 与「编辑此条」共用同一套三段式布局，但不依赖任何已有条目 —— 这是从 ⋮ 菜单
     * 直接添加的入口，不需要先打开某个网页再收藏。
     */
    private fun showNewItemDialog() {
        viewLifecycleOwner.lifecycleScope.launch {
            val folders = repository.allFoldersOnce()
            val choices = folderChoices(folders)
            var selectedFolderId = folderId
            var selectedLabel = choices.firstOrNull { it.second == selectedFolderId }?.first
                ?: getString(R.string.bookmark_root)

            val nameInput = EditText(requireContext()).apply {
                hint = getString(R.string.bookmark_name)
                setSingleLine(true)
            }
            val urlInput = EditText(requireContext()).apply {
                hint = getString(R.string.bookmark_url_hint)
                setSingleLine(true)
                inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            // 网址优先聚焦：新建时绝大多数情况是先贴链接。
            urlInput.requestFocus()
            val location = TextView(requireContext()).apply {
                text = "$selectedLabel  ›"
                setTextSize(14f)
                setTextColor(requireContext().getColor(R.color.text_primary))
                setPadding(dp(4), dp(12), dp(4), dp(12))
            }
            location.setOnClickListener {
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.bookmark_location)
                    .setSingleChoiceItems(
                        choices.map { it.first }.toTypedArray(),
                        choices.indexOfFirst { it.second == selectedFolderId }.coerceAtLeast(0)
                    ) { dialog, which ->
                        selectedFolderId = choices[which].second
                        selectedLabel = choices[which].first
                        location.text = "$selectedLabel  ›"
                        dialog.dismiss()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            val box = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(nameInput)
                addView(urlInput)
                addView(TextView(requireContext()).apply {
                    text = getString(R.string.bookmark_location)
                    setTextSize(12f)
                    setTextColor(requireContext().getColor(R.color.text_secondary))
                    setPadding(dp(4), dp(10), 0, 0)
                })
                addView(location)
            }
            val dialog = AlertDialog.Builder(requireContext())
                .setTitle(R.string.bookmark_new)
                .setView(box)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            // 手动接管确定键：网址无效时保持对话框打开，避免静默失败。
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val url = normalizeBookmarkUrl(urlInput.text.toString())
                    if (url == null) {
                        urlInput.error = getString(R.string.bookmark_url_invalid)
                        return@setOnClickListener
                    }
                    val title = nameInput.text.toString().trim().ifEmpty { hostOf(url).ifEmpty { url } }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.addItem(url, title, selectedFolderId)
                    }
                    dialog.dismiss()
                }
            }
            dialog.show()
        }
    }

    /** 补全协议：用户只打 `example.com` 也能存；明显不像网址的输入直接拒绝。 */
    private fun normalizeBookmarkUrl(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val withScheme = when {
            text.startsWith("http://", true) || text.startsWith("https://", true) -> text
            text.contains("://") -> return null
            else -> "https://$text"
        }
        val uri = runCatching { android.net.Uri.parse(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return withScheme
    }

    private fun showNewFolderDialog() {
        val input = EditText(requireContext())
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.folder_name)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.addFolder(name, folderId)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- 拖动排序 ----

    /** 按住右侧 ☰ 上下拖动：拖动期间禁止外层滚动，松手后按当前展示顺序重排。 */
    private fun bookmarkDragListener(
        item: BookmarkItem,
        row: View,
        displayedItems: List<BookmarkItem>,
        itemRows: MutableList<View>
    ): View.OnTouchListener {
        var startY = 0f
        var fromIndex = -1
        var dragIndex = -1
        return View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    fromIndex = displayedItems.indexOfFirst { it.id == item.id }
                    dragIndex = fromIndex
                    startY = event.rawY
                    row.elevation = dp(8).toFloat()
                    (row.parent as? ViewGroup)?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (fromIndex < 0) {
                        false
                    } else {
                        row.translationY = event.rawY - startY
                        val center = row.top + row.translationY + row.height / 2f
                        dragIndex = itemRows.indexOfFirst { center < it.top + it.height / 2f }
                            .let { if (it < 0) itemRows.lastIndex else it }
                        true
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    (row.parent as? ViewGroup)?.requestDisallowInterceptTouchEvent(false)
                    row.translationY = 0f
                    row.elevation = 0f
                    if (fromIndex >= 0 && dragIndex in displayedItems.indices &&
                        fromIndex != dragIndex
                    ) {
                        val reordered = displayedItems.toMutableList()
                        val moved = reordered.removeAt(fromIndex)
                        reordered.add(dragIndex.coerceIn(0, reordered.size), moved)
                        sortMode = "manual"
                        AppServices.settings.setBookmarkSort(sortMode)
                        viewLifecycleOwner.lifecycleScope.launch {
                            repository.reorderItems(reordered)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ---- 导入导出 ----

    private fun showExportChooser() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.bookmark_export)
            .setItems(
                arrayOf(
                    getString(R.string.bookmark_format_html),
                    getString(R.string.bookmark_format_json)
                )
            ) { _, which ->
                val json = which == 1
                askIncludeSecret(json)
            }
            .show()
    }

    /**
     * 选完格式后再问「要不要连私密书签一起导出」。
     *
     * 默认导出不含私密书签，而且要**明确告知这是明文**：私密书签一旦写进普通导出文件，
     * 数据保护就没了 —— 文件落在 Download，任何应用可读，云盘/聊天软件都可能自动同步。
     * 所以这一项需要单独确认并验证身份，不能默默带上。
     */
    private fun askIncludeSecret(json: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            val secretCount = repository.secretCountForHint()
            if (secretCount <= 0) {
                runExport(json, includeSecret = false)
                return@launch
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.bookmark_export_secret_title)
                .setMessage(getString(R.string.bookmark_export_secret_message, secretCount))
                .setPositiveButton(R.string.bookmark_export_with_secret) { _, _ ->
                    // 带私密书签 = 降级成明文文件，必须验证身份。
                    SecretGuard.ensurePasswordConfigured(this@BookmarkFragment) {
                        if (!isAdded || view == null) return@ensurePasswordConfigured
                        SecretGuard.ensure(
                            this@BookmarkFragment,
                            R.string.bookmark_export_with_secret
                        ) { ok ->
                            if (!isAdded || view == null) return@ensure
                            if (ok) runExport(json, includeSecret = true)
                        }
                    }
                }
                .setNegativeButton(R.string.bookmark_export_only_public) { _, _ ->
                    runExport(json, includeSecret = false)
                }
                .show()
        }
    }

    private fun runExport(json: Boolean, includeSecret: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            val items = repository.allItemsOnce()
            var folders = repository.allFoldersOnce()
            var secretItems: List<BookmarkItem> = emptyList()
            if (includeSecret) {
                // 私密条目要连同私密文件夹一起导出，否则恢复时层级全塌到根级 ——
                // 只导条目就是「文件夹没了」的原因。
                SecretSession.unlock()
                try {
                    secretItems = repository.secretItemsOnce()
                    val secretFolders = repository.secretFoldersOnce()
                    if (secretFolders.isNotEmpty()) {
                        // 关键：私密文件夹的父级可能指向普通文件夹或 null，
                        // 这里统一改成 null，让它们成为导出文件里的「顶级文件夹」。
                        // 否则导入到另一台设备时父级 id 不存在，整棵树会被丢掉。
                        folders = folders + secretFolders.map { it.copy(parentFolderId = null) }
                    }
                } finally {
                    SecretSession.lock()
                }
            }
            val allItems = if (secretItems.isEmpty()) items else items + secretItems
            val ext = if (json) "json" else "html"
            val mime = if (json) "application/json" else "text/html"
            val body = if (json) {
                com.sii.browser.data.BookmarkJson.export(allItems, folders)
            } else {
                com.sii.browser.data.BookmarkHtml.export(allItems, folders)
            }
            val name = "sii-bookmarks-${System.currentTimeMillis()}.$ext"
            val path = FileExchange.writeBytesToDownloads(
                requireContext(), name, mime, body.toByteArray(Charsets.UTF_8)
            )
            if (path == null) {
                toast(R.string.rules_import_failed)
                return@launch
            }
            toastExportResult(path)
            // 没带私密书签时补一句提醒，避免用户以为备份是完整的。
            if (!includeSecret) {
                val remain = repository.secretCountForHint()
                if (remain > 0) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.bookmark_export_secret_hint, remain),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun toastExportResult(path: String?) {
        Toast.makeText(
            requireContext(),
            if (path != null) getString(R.string.data_exported_path, path)
            else getString(R.string.rules_import_failed),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 导入：按内容自动区分 JSON 备份与 Netscape HTML，两种都支持。 */
    private fun applyImport(uri: android.net.Uri) {
        val text = FileExchange.readText(requireContext(), uri)
        if (text.isNullOrBlank()) {
            Toast.makeText(requireContext(), R.string.rules_import_empty, Toast.LENGTH_SHORT).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            // 私密书签备份是加密的，普通书签页不处理，直接指引用户去私密页导入。
            if (com.sii.browser.data.SecretBookmarkFile.looksLikeSecret(text)) {
                Toast.makeText(
                    requireContext(), R.string.secret_import_wrong_page, Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            if (com.sii.browser.data.BookmarkJson.looksLikeJson(text)) {
                val document = com.sii.browser.data.BookmarkJson.parse(text)
                if (document == null) {
                    Toast.makeText(requireContext(), R.string.rules_import_failed, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                // 格式合法但内容为空（例如导出时全部书签都是私密书签）：
                // 这不是「格式不对」，要说清原因，否则用户会以为是文件坏了。
                if (document.folders.isEmpty() && document.items.isEmpty()) {
                    Toast.makeText(
                        requireContext(), R.string.bookmark_import_empty_backup, Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val result = importJsonDocument(document)
                toastImportResult(result.first, result.second)
                return@launch
            }
            val entries = runCatching { com.sii.browser.data.BookmarkHtml.parse(text) }
                .getOrDefault(emptyList())
            if (entries.isEmpty()) {
                Toast.makeText(requireContext(), R.string.rules_import_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val result = importHtmlEntries(entries)
            toastImportResult(result.first, result.second)
        }
    }

    private fun toastImportResult(items: Int, folders: Int) {
        Toast.makeText(
            requireContext(),
            getString(R.string.bookmark_import_done, items, folders),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** HTML 导入：按路径逐层建目录，同父同名复用；同目录同 URL 去重。 */
    private suspend fun importHtmlEntries(
        entries: List<com.sii.browser.data.BookmarkHtml.ImportedEntry>
    ): Pair<Int, Int> {
        var folderCount = 0
        var itemCount = 0
        val existing = repository.allItemsOnce().map { it.folderId to it.url }.toHashSet()
        entries.forEach { entry ->
            val folderId = ensureFolderPath(entry.folderPath) { folderCount++ }
            val url = entry.url.trim()
            if (url.isBlank()) return@forEach
            if (!existing.add(folderId to url)) return@forEach
            repository.addItem(url, entry.title.ifBlank { url }, folderId)
            itemCount++
        }
        return itemCount to folderCount
    }

    /** JSON 导入：按 id 映射重建层级，同父同名复用，已存在的同目录 URL 跳过。 */
    private suspend fun importJsonDocument(
        document: com.sii.browser.data.BookmarkJson.Document
    ): Pair<Int, Int> {
        var folderCount = 0
        val idMap = mutableMapOf<String, String>()
        val remaining = document.folders.toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining
                .filter { it.parent == null || idMap.containsKey(it.parent) }
                .sortedBy { it.order }
            if (ready.isEmpty()) break
            ready.forEach { folder ->
                val parent = folder.parent?.let { idMap[it] }
                val reuse = repository.childFoldersOnce(parent).firstOrNull { it.title == folder.title }
                val id = reuse?.id ?: repository.addFolder(folder.title, parent).also { folderCount++ }.id
                idMap[folder.id] = id
                remaining.remove(folder)
            }
        }
        var itemCount = 0
        val existing = repository.allItemsOnce().map { it.folderId to it.url }.toHashSet()
        document.items.sortedBy { it.order }.forEach { item ->
            val folderId = item.folder?.let { idMap[it] }
            val url = item.url.trim()
            if (url.isBlank()) return@forEach
            if (!existing.add(folderId to url)) return@forEach
            repository.addItem(url, item.title.ifBlank { url }, folderId)
            itemCount++
        }
        return itemCount to folderCount
    }

    /** 沿路径确保文件夹存在，返回最深一层的 id；新建时回调计数。 */
    private suspend fun ensureFolderPath(path: List<String>, onCreated: () -> Unit): String? {
        var parent: String? = null
        path.forEach { name ->
            val existing = repository.childFoldersOnce(parent).firstOrNull { it.title == name }
            parent = existing?.id ?: repository.addFolder(name, parent).also { onCreated() }.id
        }
        return parent
    }

    private fun confirmDelete(message: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(requireContext())
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> onConfirm() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(resId: Int) {
        Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    private fun hostOf(url: String): String =
        runCatching { android.net.Uri.parse(url).host }.getOrNull().orEmpty()

    private fun colorOf(url: String): Int {
        var h = 0
        url.forEach { h = h * 31 + it.code }
        return COLORS[Math.floorMod(h, COLORS.size)]
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 书签页在回退栈里的统一标记，页头返回按它整体关闭。 */
        const val BACK_STACK = "bookmarks"
        private const val ARG_FOLDER = "folder_id"

        fun args(folderId: String?): Bundle? =
            folderId?.let { bundleOf(ARG_FOLDER to it) }
        private val COLORS = intArrayOf(
            0xFF2F7CF6.toInt(), 0xFF34C28F.toInt(), 0xFFF2984A.toInt(), 0xFF8A6FF0.toInt(),
            0xFFE5537A.toInt(), 0xFF3AB3C9.toInt(), 0xFFC9A23A.toInt(), 0xFF6D7F95.toInt()
        )
    }
}