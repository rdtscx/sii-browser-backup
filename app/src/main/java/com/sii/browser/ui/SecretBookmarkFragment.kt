// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.sii.browser.R
import com.sii.browser.core.privacy.SecretGuard
import com.sii.browser.core.privacy.SecretSession
import com.sii.browser.data.db.BookmarkItem
import com.sii.browser.data.db.BookmarkFolder
import com.sii.browser.di.AppServices
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 私密书签：验证通过后才显示列表。
 *
 * 职责分工（改动前先读）：
 * - **验证**：`SecretGuard.ensure()` —— 密码是根凭据，指纹只是快捷方式。
 * - **解锁状态**：`SecretSession`，全应用唯一真相源。
 * - **数据门禁**：`BookmarkRepository` 的 private 方法自己检查 `SecretSession.isUnlocked()`，
 *   本页只是「第一个调用方」，即便这里漏判也拿不到数据。
 *
 * 本页要做对的三件事：
 * 1. 锁定态**不渲染 ⋮ 菜单**（上一版留了菜单，导致清空/导出无需密码）。
 * 2. 所有破坏性动作（清空、全部移出、导入）与导出动作再各验证一次。
 * 3. 点开条目时按站点压制浏览历史，否则「历史」页直接暴露私下看了什么。
 *
 * 不做防截屏（用户明确不要）：目的是「别人拿到手机翻书签列表时看不到」，不是防录屏取证。
 * 为避免误清无痕模式的 FLAG_SECURE，本页完全不碰该 flag。
 */
class SecretBookmarkFragment : Fragment() {

    private lateinit var container: LinearLayout
    private var items: List<BookmarkItem> = emptyList()
    /** 当前私密文件夹（null = 私密根级）。 */
    private var currentFolder: BookmarkFolder? = null
    /** 进入文件夹的路径栈，用于「上一层」。 */
    private val folderStack = ArrayDeque<BookmarkFolder>()
    /** 当前层级的私密子文件夹。 */
    private var folders: List<BookmarkFolder> = emptyList()
    /** 首次数据是否已到：没到就不显示「还没有私密书签」，否则有数据时会闪一下空态。 */
    private var dataReady = false
    private var unlocked = false
    private var loaded = false
    private var authInFlight = false
    private var lockHint = 0
    /** 自动弹过验证就不再自动弹：用户取消后停在锁定态，等他主动点「验证身份」。 */
    private var autoPrompted = false
    private var observeJob: Job? = null

    /** 离开前是否已解锁：回到前台时若之前是解锁态（被 onStop 上锁），再自动弹一次。 */
    private var wasUnlockedBeforeStop = false

    /** 页头 ⋮ 按钮，锁定态要隐藏。 */
    private var menuButton: View? = null

    private val repository get() = AppServices.bookmarkRepository

    /** 加密备份文件选择器。 */
    private val importLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        pickerInFlight = false
        if (uri != null) importEncrypted(uri)
    }

    /**
     * 系统文件选择器打开期间不要上锁。
     *
     * 选文件会把 Activity 带到后台触发 [onStop]，但用户身份没变；如果照常上锁，
     * 回来后解密写入会被数据层门禁拒绝，表现为「导入 0 个」。
     */
    private var pickerInFlight = false

    override fun onDestroyView() {
        observeJob?.cancel()
        observeJob = null
        if (::container.isInitialized) container.removeAllViews()
        super.onDestroyView()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        parent: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(requireContext().getColor(R.color.bg_page))
        val header = PageHeader.build(
            requireContext(),
            getString(R.string.menu_secret_bookmarks),
            onBack = { closePage() },
            onMenu = { anchor -> showMenu(anchor) }
        )
        addView(header)
        // ⋮ 在锁定态必须隐藏：上一版留了它，导致清空/导出全都不用密码。
        menuButton = header.findViewWithTag(PageHeader.MENU_TAG)
        menuButton?.visibility = View.GONE
        addView(View(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(requireContext().getColor(R.color.divider))
        })
        container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(20))
        }
        addView(
            CardList.scroll(requireContext(), container),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 完全没有配置保护 = 从没用过私密书签，直接进（此时库里也没私密数据）。
        if (!SecretGuard.hasProtection() || SecretSession.isUnlocked()) {
            enterUnlocked()
            return
        }
        // 有保护但没密码（历史状态：只开过指纹）：必须先补设密码，
        // 否则「指纹坏了就永久进不去」，而且各入口行为会不一致。
        if (!SecretGuard.hasPassword()) {
            render()
            view.post {
                if (!isAdded || this.view == null) return@post
                SecretGuard.ensurePasswordConfigured(this) {
                    if (!isAdded || this.view == null) return@ensurePasswordConfigured
                    enterUnlocked()
                }
            }
            return
        }
        render()
        view.post { if (isAdded && this.view != null) autoUnlock() }
    }

    /** 进页面自动弹一次验证。只弹一次：用户取消不能立刻再弹（会无限弹窗）。 */
    private fun autoUnlock() {
        if (autoPrompted) return
        autoPrompted = true
        requestUnlock()
    }

    /**
     * 切后台后回来重新验证：防「按 Home 再回来」偷看。
     *
     * 用 onStop 而不是 onPause：指纹弹窗是页内 Dialog Fragment 不触发 onStop。
     */
    override fun onStop() {
        super.onStop()
        if (authInFlight) return
        // 系统选文件不算离开：此时上锁会让后续写入被数据层拒绝。
        if (pickerInFlight) return
        if (unlocked) {
            wasUnlockedBeforeStop = true
            lockNow()
        }
    }

    override fun onResume() {
        super.onResume()
        // 只有「之前是解锁态、被 onStop 上锁」才自动弹，避免「取消 → 又弹」死循环。
        if (wasUnlockedBeforeStop && !unlocked) {
            wasUnlockedBeforeStop = false
            autoPrompted = false
            view?.post { if (isAdded && this.view != null) autoUnlock() }
        }
    }

    /** 关闭页面时要确保上锁，否则下次进来会「已解锁」。 */
    override fun onDestroy() {
        SecretSession.lock()
        super.onDestroy()
    }

    private fun enterUnlocked() {
        unlocked = true
        lockHint = 0
        SecretSession.unlock()
        menuButton?.visibility = View.VISIBLE
        render()
        load()
    }

    /** 上锁：状态、会话、界面一起收。 */
    private fun lockNow() {
        unlocked = false
        SecretSession.lock()
        menuButton?.visibility = View.GONE
        if (::container.isInitialized) render()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        reload()
    }

    /** 按当前文件夹重新订阅数据（进/出文件夹时调用）。 */
    private fun reload() {
        observeJob?.cancel()
        val folderId = currentFolder?.id
        observeJob = viewLifecycleOwner.lifecycleScope.launch {
            launch {
                repository.secretItemsInFolder(folderId).collect { list ->
                    items = list
                    dataReady = true
                    if (isAdded && ::container.isInitialized) render()
                }
            }
            launch {
                repository.secretChildFolders(folderId).collect { list ->
                    folders = list
                    dataReady = true
                    if (isAdded && ::container.isInitialized) render()
                }
            }
        }
    }

    /**
     * 要求验证一次身份（不改解锁状态），供破坏性与导出动作使用。
     *
     * 验证期间置 authInFlight：指纹/密码弹窗可能把 Activity 送到后台，
     * 若此时被 [onStop] 上锁，紧接着的动作会被数据层门禁拒绝 ——
     * 表现就是「验证通过了却什么也没做」。
     */
    private fun requireAuth(titleRes: Int, onOk: () -> Unit) {
        if (!isAdded || view == null || authInFlight) return
        authInFlight = true
        SecretGuard.ensure(this, titleRes) { ok ->
            authInFlight = false
            if (!isAdded || view == null) return@ensure
            if (ok) onOk()
        }
    }

    /** 进页面/手动重试时的解锁验证。 */
    private fun requestUnlock() {
        if (!isAdded || view == null || authInFlight) return
        if (!SecretGuard.hasProtection()) {
            enterUnlocked()
            return
        }
        // 历史状态（有指纹无密码）：先补密码，不能只靠指纹。
        if (!SecretGuard.hasPassword()) {
            authInFlight = true
            SecretGuard.ensurePasswordConfigured(this) {
                authInFlight = false
                if (!isAdded || view == null) return@ensurePasswordConfigured
                enterUnlocked()
            }
            return
        }
        authInFlight = true
        SecretGuard.ensure(this, R.string.secret_lock_title) { ok ->
            authInFlight = false
            if (!isAdded || view == null) return@ensure
            if (ok) {
                wasUnlockedBeforeStop = false
                enterUnlocked()
            } else {
                lockHint = 0
                render()
            }
        }
    }

    // ---- 列表 ----

    private fun render() {
        if (!::container.isInitialized) return
        container.removeAllViews()
        if (!unlocked) {
            renderLock()
            return
        }
        // 首帧数据还没到：先渲染空白，避免「还没有私密书签」空态一闪而过。
        if (!dataReady) return
        renderPathBar()
        if (items.isEmpty() && folders.isEmpty()) {
            container.addView(TextView(requireContext()).apply {
                text = getString(
                    if (currentFolder == null) R.string.secret_empty
                    else R.string.secret_folder_is_empty
                )
                setTextSize(13f)
                setTextColor(requireContext().getColor(R.color.text_secondary))
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(60), dp(8), dp(8))
            })
            return
        }
        // 文件夹在前、书签在后，和普通书签页的顺序一致。
        val rows = mutableListOf<View>()
        folders.forEach { rows.add(folderRow(it)) }
        items.forEach { rows.add(itemRow(it)) }
        val card = CardList.pageCard(requireContext())
        CardList.addRows(card, rows)
        container.addView(card)
        if (currentFolder == null) {
            container.addView(TextView(requireContext()).apply {
                text = getString(R.string.secret_no_history_note)
                setTextSize(12f)
                setTextColor(requireContext().getColor(R.color.text_secondary))
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(16), dp(18), 0)
                setLineSpacing(0f, 1.8f)
            })
        }
    }

    /** 在子文件夹里时显示「← 上一层」和当前文件夹名。 */
    private fun renderPathBar() {
        val folder = currentFolder ?: return
        val context = requireContext()
        container.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(8))
            addView(TextView(context).apply {
                text = getString(R.string.secret_up_level)
                setTextSize(14f)
                setTextColor(ThemeAccent.color(context))
                setPadding(0, dp(6), 0, dp(6))
                setOnClickListener { goUp() }
            })
            addView(TextView(context).apply {
                text = folder.title
                setTextSize(14f)
                setTextColor(context.getColor(R.color.text_secondary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
    }

    private fun goUp() {
        // 父级在进入子文件夹时已经持有，不必再查一次（避免在非挂起上下文调用挂起函数）。
        currentFolder = folderStack.removeLastOrNull()
        reload()
    }

    private fun folderRow(folder: BookmarkFolder): View {
        val context = requireContext()
        return CardList.row(context).apply {
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_folder)
                imageTintList = android.content.res.ColorStateList.valueOf(context.getColor(R.color.text_secondary))
                gravity = Gravity.CENTER
                scaleType = ImageView.ScaleType.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(12) }
            })
            addView(TextView(context).apply {
                text = folder.title
                setTextSize(14f)
                setTextColor(context.getColor(R.color.text_primary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener {
                folderStack.addLast(folder)
                currentFolder = folder
                reload()
            }
            setOnLongClickListener {
                showFolderContext(folder, this)
                true
            }
        }
    }

    private fun renderLock() {
        val context = requireContext()
        val card = CardList.pageCard(context)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(34), dp(24), dp(24))
        }
        box.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_m_privacy_lock)
            imageTintList = android.content.res.ColorStateList.valueOf(context.getColor(R.color.text_secondary))
            scaleType = ImageView.ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        })
        box.addView(TextView(context).apply {
            text = getString(R.string.secret_locked)
            setTextSize(14f)
            setTextColor(context.getColor(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        if (lockHint != 0) {
            box.addView(TextView(context).apply {
                text = getString(lockHint)
                setTextSize(12f)
                setTextColor(context.getColor(R.color.text_secondary))
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            })
        }
        box.addView(TextView(context).apply {
            text = getString(R.string.pwd_unlock_action)
            setTextSize(14f)
            setTextColor(ThemeAccent.color(context))
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(16), dp(20), dp(4))
            setOnClickListener { requestUnlock() }
        })
        card.addView(box)
        container.addView(card)
    }

    private fun itemRow(item: BookmarkItem): View {
        val context = requireContext()
        return CardList.row(context).apply {
            addView(letterAvatar(item))
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = item.title.ifEmpty { item.url }
                    setTextSize(14f)
                    setTextColor(context.getColor(R.color.text_primary))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    text = hostOf(item.url).ifEmpty { item.url }
                    setTextSize(12f)
                    setTextColor(context.getColor(R.color.text_secondary))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
            }
            addView(column, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ))
            setOnClickListener { openSecret(item) }
            setOnLongClickListener {
                showItemContext(item, this)
                true
            }
        }
    }

    /** 首字母色块：沿用书签页的视觉，不用网站图标（避免私密站点的图标发请求留痕）。 */
    private fun letterAvatar(item: BookmarkItem): View {
        val context = requireContext()
        val size = dp(38)
        return FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(colorOf(item.url))
            }
            clipToOutline = true
            addView(TextView(context).apply {
                text = (item.title.ifEmpty { item.url }).take(1).uppercase()
                setTextSize(16f)
                setTextColor(android.graphics.Color.WHITE)
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            })
        }
    }

    // ---- 操作 ----

    private fun openSecret(item: BookmarkItem) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { repository.markOpened(item) }
        }
        // 这一次跳转不写历史：按目标站点压制，覆盖 about:blank 与新标签过渡页。
        AppServices.suppressHistoryFor(item.url)
        AppServices.pendingOpenUrl = item.url
        AppServices.pendingOpenUrlNewTab = true
        SecretSession.lock()
        parentFragmentManager.popBackStack(
            null,
            androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE
        )
    }

    private fun showFolderContext(folder: BookmarkFolder, anchor: View) {
        MenuPopup.show(
            anchor,
            listOf(
                MenuPopup.Item(getString(R.string.secret_rename)) {
                    showRenameFolderDialog(folder)
                },
                MenuPopup.Item(getString(R.string.secret_move_out)) {
                    requireAuth(R.string.secret_move_out) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            // 移出时保留文件夹结构（用户明确要求）。
                            repository.moveSecretFolderOut(folder)
                            toast(R.string.secret_move_out_done)
                            // 无条件刷新：原来只在「正停在该文件夹内」时才 reload，
                            // 结果在根级移出子文件夹后列表不动，看起来像没移出去。
                            if (currentFolder?.id == folder.id ||
                                folderStack.any { it.id == folder.id }
                            ) {
                                currentFolder = null
                                folderStack.clear()
                            }
                            reload()
                        }
                    }
                }
            )
        )
    }

    private fun showRenameFolderDialog(folder: BookmarkFolder) {
        val input = EditText(requireContext()).apply { setText(folder.title) }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.secret_rename)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val title = input.text.toString().trim()
                if (title.isNotEmpty()) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.renameSecretFolder(folder, title)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 新建私密文件夹（建在当前层级下）。 */
    private fun showNewFolderDialog() {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.bookmark_name)
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.secret_new_folder)
            .setView(input)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = input.text.toString().trim()
                if (title.isEmpty()) {
                    input.error = getString(R.string.bookmark_name)
                    return@setOnClickListener
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    repository.addSecretFolder(title, currentFolder?.id)
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showItemContext(item: BookmarkItem, anchor: View) {
        MenuPopup.show(
            anchor,
            listOf(
                MenuPopup.Item(getString(R.string.secret_rename)) { showRenameDialog(item) },
                MenuPopup.Item(getString(R.string.menu_copy_link)) { copyLink(item.url) },
                MenuPopup.Item(getString(R.string.secret_move_out)) {
                    requireAuth(R.string.secret_move_out) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            repository.moveSecretOut(item)
                            toast(R.string.secret_move_out_done)
                        }
                    }
                },
                MenuPopup.Item(getString(R.string.delete)) {
                    requireAuth(R.string.secret_delete_confirm) {
                        confirm(getString(R.string.secret_delete_confirm)) {
                            viewLifecycleOwner.lifecycleScope.launch {
                                repository.deleteSecretItem(item)
                            }
                        }
                    }
                }
            )
        )
    }

    private fun showMenu(anchor: View) {
        // 双保险：锁定态页面根本不显示菜单按钮，这里再拦一次。
        if (!unlocked) return
        MenuPopup.show(
            anchor,
            listOf(
                MenuPopup.Item(getString(R.string.secret_new)) { showNewDialog() },
                MenuPopup.Item(getString(R.string.secret_new_folder)) { showNewFolderDialog() },
                MenuPopup.Item(getString(R.string.secret_export)) {
                    requireAuth(R.string.secret_export) { exportEncrypted() }
                },
                MenuPopup.Item(getString(R.string.secret_import)) {
                    requireAuth(R.string.secret_import) {
                        pickerInFlight = true
        importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                },
                MenuPopup.Item(getString(R.string.secret_move_all_out)) {
                    requireAuth(R.string.secret_move_all_out) {
                        confirm(getString(R.string.secret_move_all_out_confirm)) {
                            viewLifecycleOwner.lifecycleScope.launch {
                                // 条目与文件夹一起移出，避免留下空私密文件夹。
                                repository.moveAllSecretOut()
                                currentFolder = null
                                folderStack.clear()
                                toast(R.string.secret_move_out_done)
                                reload()
                            }
                        }
                    }
                },
                MenuPopup.Item(getString(R.string.secret_clear)) {
                    requireAuth(R.string.secret_clear) {
                        confirm(getString(R.string.secret_clear_confirm)) {
                            viewLifecycleOwner.lifecycleScope.launch {
                                repository.clearSecret()
                                toast(R.string.secret_cleared)
                            }
                        }
                    }
                }
            )
        )
    }

    // ---- 加密导入导出 ----

    /**
     * 导出：必须是加密的。
     *
     * 私密书签如果落成明文 JSON 放在 Download 目录，任何应用都能读，
     * 那「藏起来」就只剩一个界面效果。所以这里强制要密码 —— 导出密码是**另一把**，
     * 与解锁密码无关，这样把备份交给别人也不暴露自己的解锁口令。
     */
    private fun exportEncrypted() {
        viewLifecycleOwner.lifecycleScope.launch {
            val list = repository.secretItemsOnce()
            if (list.isEmpty()) {
                toast(R.string.secret_export_empty)
                return@launch
            }
            // 文件夹也要一起导出，否则恢复后层级全塌成根级。
            val folders = repository.secretFoldersOnce()
            promptExportPassword { password ->
                if (password.isNullOrBlank()) return@promptExportPassword
                if (password.length < SecretGuard.MIN_PASSWORD_LENGTH) {
                    toast(R.string.secret_export_password_short)
                    return@promptExportPassword
                }
                doExport(list, folders, password)
            }
        }
    }

    /** 加密并写入 Download。PBKDF2 放 IO 线程，不占主线程。 */
    private fun doExport(
        list: List<BookmarkItem>,
        folders: List<BookmarkFolder>,
        password: String
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val encrypted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.sii.browser.data.SecretBookmarkFile.encrypt(list, folders, password)
            }
            if (encrypted == null) {
                toast(R.string.secret_export_failed)
                return@launch
            }
            val name = "sii-secret-${System.currentTimeMillis()}.json"
            val path = FileExchange.writeBytesToDownloads(
                requireContext(), name, "application/json",
                encrypted.toByteArray(Charsets.UTF_8)
            )
            toast(
                if (path != null) getString(R.string.data_exported_path, path)
                else getString(R.string.secret_export_failed)
            )
        }
    }

    private fun importEncrypted(uri: android.net.Uri) {
        val text = FileExchange.readText(requireContext(), uri)
        if (text.isNullOrBlank()) {
            toast(R.string.rules_import_empty)
            return
        }
        if (!com.sii.browser.data.SecretBookmarkFile.looksLikeSecret(text)) {
            toast(R.string.secret_import_wrong_file)
            return
        }
        promptImportPassword { password ->
            if (password.isNullOrBlank()) return@promptImportPassword
            doImport(text, password)
        }
    }

    /** 解密 + 走公共恢复逻辑（文件夹层级一起还原）。 */
    private fun doImport(text: String, password: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val restored = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.sii.browser.data.SecretBookmarkFile.decrypt(text, password)
            }
            if (restored == null) {
                toast(R.string.secret_import_password_wrong)
                return@launch
            }
            if (restored.items.isEmpty()) {
                toast(R.string.secret_import_empty)
                return@launch
            }
            // 用与「备份恢复」相同的实现，避免两条路径再次分家
            // （上一版就是这里漏了文件夹，导致导出再导入层级全丢）。
            val added = repository.restoreSecretTree(
                folders = restored.folders.map { Triple(it.id, it.title, it.parentId) },
                items = restored.items.map { Triple(it.title, it.url, it.folderId) }
            )
            toast(getString(R.string.secret_import_done, added))
            currentFolder = null
            folderStack.clear()
            reload()
        }
    }

    /** 备份密码输入框（导出/导入各用一次，文案不同）。 */
    private fun promptExportPassword(onConfirm: (String?) -> Unit) {
        promptPasswordDialog(
            R.string.secret_export,
            R.string.secret_export_password_message,
            onConfirm
        )
    }

    private fun promptImportPassword(onConfirm: (String?) -> Unit) {
        promptPasswordDialog(
            R.string.secret_import,
            R.string.secret_import_password_message,
            onConfirm
        )
    }

    private fun promptPasswordDialog(title: Int, message: Int, onConfirm: (String?) -> Unit) {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.secret_password_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onConfirm(input.text.toString())
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> onConfirm(null) }
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    private fun showNewDialog() {
        val nameInput = EditText(requireContext()).apply {
            hint = getString(R.string.bookmark_name)
            setSingleLine(true)
        }
        val urlInput = EditText(requireContext()).apply {
            hint = getString(R.string.bookmark_url_hint)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        urlInput.requestFocus()
        val box = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(nameInput)
            addView(urlInput)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.secret_new)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        // 手动接管确定键：网址无效时保持对话框打开，避免静默失败。
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = normalizeUrl(urlInput.text.toString())
                if (url == null) {
                    urlInput.error = getString(R.string.bookmark_url_invalid)
                    return@setOnClickListener
                }
                val title = nameInput.text.toString().trim().ifEmpty { hostOf(url).ifEmpty { url } }
                viewLifecycleOwner.lifecycleScope.launch {
                    repository.addSecretItemInFolder(url, title, currentFolder?.id)
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showRenameDialog(item: BookmarkItem) {
        val input = EditText(requireContext()).apply { setText(item.title) }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.secret_rename)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val title = input.text.toString().trim()
                if (title.isNotEmpty()) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.renameItem(item, title)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copyLink(url: String) {
        val clipboard = requireContext()
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(null, url))
        toast(R.string.link_copied)
    }

    private fun confirm(message: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(requireContext())
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> onConfirm() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 补全协议；明显不像网址的输入直接拒绝（与书签页同一规则）。 */
    private fun normalizeUrl(raw: String): String? {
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

    private fun closePage() {
        SecretSession.lock()
        val fm = parentFragmentManager
        fm.popBackStackImmediate(
            BACK_STACK,
            androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE
        )
    }

    private fun hostOf(url: String): String =
        runCatching { android.net.Uri.parse(url).host }.getOrNull().orEmpty()

    private fun colorOf(url: String): Int {
        var h = 0
        url.forEach { h = h * 31 + it.code }
        return COLORS[Math.floorMod(h, COLORS.size)]
    }

    private fun toast(resId: Int) {
        Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val BACK_STACK = "secretbookmarks"

        private val COLORS = intArrayOf(
            0xFF2F7CF6.toInt(), 0xFF34C28F.toInt(), 0xFFF2984A.toInt(), 0xFF8A6FF0.toInt(),
            0xFFE5537A.toInt(), 0xFF3AB3C9.toInt(), 0xFFC9A23A.toInt(), 0xFF6D7F95.toInt()
        )
    }
}