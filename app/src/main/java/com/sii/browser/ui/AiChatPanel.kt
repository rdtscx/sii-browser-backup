// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.sii.browser.R
import com.sii.browser.core.ai.AiClient
import com.sii.browser.di.AppServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 助手浮窗：抓当前页正文，预设「摘要 / 要点 / 译中文」+ 自由追问。
 *
 * 底部 sheet 与菜单面板同款交互（拖拽关闭）；非流式，一次请求一段回复。
 * 未配置 Key 时显示引导卡；回答长按可复制/分享。
 */
class AiChatPanel(
    private val context: Context,
    private val lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    /** 抓当前页正文；由 BrowserFragment 提供。 */
    private val pageTextProvider: (onResult: (String?) -> Unit) -> Unit,
    /** 当前页标题，用于上下文与展示。 */
    private val pageTitle: () -> String,
    /** 打开 AI 设置页（未配置时引导跳转）。 */
    private val openSettings: () -> Unit,
    /** 面板已收起时回答完成：由宿主弹出底部提醒浮条（点了直接回到 AI 助手）。 */
    private val onReplyDoneInBackground: () -> Unit = {}
) {

    private val client = AiClient()

    /** 本轮会话消息（含 system），浮窗关闭即清。 */
    private val history = mutableListOf<AiClient.Message>()

    /** 已抓取的页正文；null = 未抓取或失败。 */
    private var pageText: String? = null
    private var pageTextState = STATE_IDLE

    /** 划词提问时选中的文字，作为上下文而非问题。 */
    private var selectionText: String? = null

    private var panelView: View? = null
    private var chatScroll: ScrollView? = null
    private var chatFlow: LinearLayout? = null
    private var input: EditText? = null
    private var sendButton: TextView? = null
    private var pageTitleView: TextView? = null
    private var statusView: TextView? = null

    /** 正在回答的问题（流式进行中；null = 空闲）。面板收起期间不清。 */
    private var streamQuestion: String? = null

    /** 流式已收到的增量文本：面板收起期间继续累积，重开时恢复。 */
    private val streamText = StringBuilder()

    /** 当前挂载的流式气泡；面板收起时为 null，回答仍在后台继续。 */
    private var streamBubble: StreamingBubble? = null

    /** 面板收起期间发生的错误，重开时补显示。 */
    private var pendingError: String? = null

    /** 会话代数：切页/清会话时递增，旧请求的回调据此丢弃。 */
    private var sessionGen = 0

    private val settings get() = AppServices.settings

    companion object {
        private const val STATE_IDLE = 0
        private const val STATE_LOADING = 1
        private const val STATE_READY = 2
        private const val STATE_FAILED = 3

        /** 正文发送上限：超出则保头去尾。 */
        private const val PAGE_TEXT_LIMIT = 12000
        private const val PAGE_HEAD_KEEP = 8000
        private const val PAGE_TAIL_KEEP = 4000

        /** 会话内保留的最大轮数（user+assistant 各算一条）。 */
        private const val HISTORY_KEEP = 12

        /** 发送按钮禁用态的透明度。 */
        private const val ALPHA_DISABLED = 0.45f
    }

    /**
     * 挂载浮窗。
     *
     * 关闭浮窗只拆视图，不清会话：history 与已渲染的气泡在下次 show 时恢复，
     * 直到浏览器切换页面（BrowserFragment 在导航时调 [resetSession]）才清空。
     */
    fun show(host: FrameLayout) {
        hide(background = false)
        val view = buildPanel()
        host.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
                bottomMargin = dp(10)
            }
        )
        panelView = view
        refreshHeader()
        // 恢复上次会话的气泡（关闭浮窗不丢记录）。
        if (history.isNotEmpty()) {
            history.forEachIndexed { index, msg ->
                if (msg.role == "user") {
                    appendBubble(msg.content, isUser = true)
                } else if (msg.role == "assistant") {
                    appendBubble(msg.content, isUser = false)
                }
            }
        }
        // 面板收起期间产生的错误，重开时补显示。
        pendingError?.let { err ->
            pendingError = null
            appendBubble(err, isUser = false, isError = true)
        }
        // 回答还在进行：补回提问与流式气泡，展示已收到的部分，发送键切「停止」。
        streamQuestion?.let { q ->
            appendBubble(q, isUser = true)
            val bubble = appendStreamingBubble()
            streamBubble = bubble
            if (streamText.isNotEmpty()) bubble.updateText(streamText.toString())
            setBusy(true)
        }
        ensurePageText()
    }

    /**
     * 只收起浮窗（不打断正在进行的回答）；会话数据保留，下次 [show] 恢复聊天记录。
     * 只有「停止」按钮或离开当前页（[resetSession]）才取消请求。
     */
    fun dismiss() {
        hide()
    }

    private fun hide(background: Boolean = true) {
        // 不 cancel：点 X / 返回键只是收起面板，回答继续在后台跑。
        streamBubble = null
        panelView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        panelView = null
    }

    /**
     * 清空会话：切换页面 / 关闭标签时由 BrowserFragment 调用。
     * 页面变了，旧页的正文与对话上下文不再有意义 —— 进行中的回答也停止。
     */
    fun resetSession() {
        client.cancel()
        sessionGen++
        // 先清流式状态再 hide()：离开页面不是「后台继续」，不发完成提醒。
        streamQuestion = null
        streamText.setLength(0)
        pendingError = null
        hide()
        history.clear()
        chatFlow?.removeAllViews()
        pageText = null
        pageTextState = STATE_IDLE
    }

    val isShowing: Boolean get() = panelView != null

    /**
     * 用选中的文字提问（划词「问 AI」）。
     *
     * 选中文字是「资料」，不是问题本身：作为上下文交给模型，
     * 用户随后在输入框写下想问什么再发送。
     */
    fun askWithSelection(text: String) {
        val selection = text.trim()
        if (selection.isEmpty()) return
        if (!configured()) {
            Toast.makeText(context, R.string.ai_error_not_configured, Toast.LENGTH_SHORT).show()
            openSettings()
            return
        }
        // 选中文本即完整上下文，清掉整页正文避免干扰。
        pageText = null
        pageTextState = STATE_READY
        selectionText = selection
        // 状态行提示已选中的内容。
        updateStatusLine()
        // 聚焦输入框，等用户提问。
        val field = input
        field?.requestFocus()
        field?.setSelection(field.text.length)
        field?.hint = context.getString(R.string.ai_ask_with_selection_hint)
        val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    /**
     * 用 AI 翻译选中文字（划词「AI 翻译」）。
     *
     * 目标语言跟随网页翻译的设置。返回翻译文本；失败返回 null。
     * 这是独立的一次性请求，不进入会话历史。
     */
    fun translateWithAi(text: String, targetLang: String): Pair<String?, String?> {
        configIssue()?.let { return null to it }
        val endpoint = settings.aiEndpoint().orEmpty()
        val key = settings.aiApiKey().orEmpty()
        val model = settings.aiModel().orEmpty()
        val prompt = context.getString(R.string.ai_translate_prompt, targetLang)
        val messages = listOf(
            AiClient.Message("system", prompt),
            AiClient.Message("user", text)
        )
        var out: String? = null
        var err: String? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        // 同步调用：划词翻译需要立刻拿到结果弹窗。
        Thread {
            try {
                val reply = client.chatStream(endpoint, key, model, messages) { delta ->
                    out = (out ?: "") + delta
                }
                if (reply.isNullOrBlank()) {
                    err = client.lastError ?: context.getString(R.string.translate_failed)
                }
            } catch (e: Exception) {
                err = e.message ?: context.getString(R.string.translate_failed)
            } finally {
                latch.countDown()
            }
        }.start()
        if (!latch.await(90, java.util.concurrent.TimeUnit.SECONDS)) {
            runCatching { client.cancel() }
            return null to context.getString(R.string.ai_translate_timeout)
        }
        return out to err
    }

    /**
     * 自定义预设：内置三个 + 用户自定义（设置里存 JSON，[ {label, prompt} ]）。
     * label 为空时回退 prompt 前 6 字。
     */
    private fun presets(): List<Pair<String, String>> {
        val builtIn = listOf(
            context.getString(R.string.ai_chip_summarize) to
                context.getString(R.string.ai_prompt_summarize),
            context.getString(R.string.ai_chip_keypoints) to
                context.getString(R.string.ai_prompt_keypoints),
            context.getString(R.string.ai_chip_translate) to
                context.getString(R.string.ai_prompt_translate)
        )
        val custom = runCatching {
            val arr = org.json.JSONArray(settings.aiCustomPresets().orEmpty())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val label = o.optString("label").trim()
                val prompt = o.optString("prompt").trim()
                if (prompt.isBlank()) null
                else label.ifBlank { prompt.take(6) } to prompt
            }
        }.getOrDefault(emptyList())
        return builtIn + custom
    }

    // ---- UI 构建 ----

    private fun buildPanel(): View {
        val context = context
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_modern_sheet)
            elevation = dp(12).toFloat()
            clipToOutline = true
            setPadding(dp(6), dp(4), dp(6), dp(2))
        }

        // 标题行：左侧「AI 助手」，中间「模型名」，右侧关闭（两侧等宽让模型名居中）
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        val titleBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBox.addView(TextView(context).apply {
            text = context.getString(R.string.ai_panel_title)
            setTextSize(15f)
            setTextColor(context.getColor(R.color.text_primary))
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL
            )
        })
        head.addView(titleBox)
        // 模型名胶囊：标题行中间（点击切换，长按去设置）
        pageTitleView = TextView(context).apply {
            setTextSize(12f)
            setTextColor(ThemeAccent.color(context))
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL
            )
            setPadding(dp(9), dp(4), dp(9), dp(4))
            setBackgroundResource(R.drawable.bg_accent_soft)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(160)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { showModelPicker() }
            setOnLongClickListener {
                openSettings()
                true
            }
        }
        head.addView(pageTitleView)
        val closeBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(UiIcons.close(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                setOnClickListener { dismiss() }
            })
        }
        head.addView(closeBox)
        root.addView(head)

        // 预设动作行
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(2), dp(16), dp(8))
        }
        // 芯片行横向滚动：自定义预设多了也不挤。
        val chipScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        presets().forEach { (label, prompt) ->
            chips.addView(TextView(context).apply {
                text = label
                setTextSize(12f)
                setTextColor(ThemeAccent.color(context))
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setBackgroundResource(R.drawable.bg_accent_soft)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(7) }
                setOnClickListener { send(prompt) }
            })
        }
        root.addView(chipScroll)

        // 正文状态行
        statusView = TextView(context).apply {
            setTextSize(11f)
            setTextColor(context.getColor(R.color.text_secondary))
            setPadding(dp(16), dp(0), dp(16), dp(6))
        }
        root.addView(statusView)

        // 对话流
        chatFlow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        chatScroll = ScrollView(context).apply { addView(chatFlow) }
        root.addView(
            chatScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        // 输入行
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        input = EditText(context).apply {
            hint = context.getString(R.string.ai_input_hint)
            // 统一圆角输入框：细描边 + 底色，跟设置页输入风格一致
            setBackgroundResource(R.drawable.bg_input_field)
            setSingleLine(false)
            maxLines = 3
            setTextSize(14f)
            setTextColor(context.getColor(R.color.text_primary))
            setHintTextColor(context.getColor(R.color.text_secondary))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val has = !s.isNullOrBlank()
                    if (!client.busy) {
                        sendButton?.isEnabled = has
                        sendButton?.alpha = if (has) 1f else ALPHA_DISABLED
                    }
                    alpha = 1f
                }
            })
        }
        inputRow.addView(
            input,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        sendButton = TextView(context).apply {
            text = context.getString(R.string.ai_send)
            setTextSize(14f)
            setTextColor(ThemeAccent.color(context))
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(4), dp(8))
            isEnabled = false
            alpha = ALPHA_DISABLED
            setOnClickListener { sendFreeForm() }
        }
        inputRow.addView(sendButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        root.addView(inputRow)

        // 未配置：引导卡覆盖输入区；已配置但历史为空显示欢迎语。
        if (!configured()) {
            chatFlow?.addView(buildOnboarding())
            input?.isEnabled = false
            input?.hint = context.getString(R.string.ai_not_configured_hint)
        } else if (history.isEmpty()) {
            chatFlow?.addView(buildWelcome())
        }
        return root
    }

    /** 已配置但还没问过：一句话欢迎，填充空对话区。 */
    private fun buildWelcome(): View = TextView(context).apply {
        text = context.getString(R.string.ai_welcome)
        setTextSize(12f)
        setTextColor(context.getColor(R.color.text_secondary))
        gravity = Gravity.CENTER
        setLineSpacing(0f, 1.5f)
        setPadding(dp(20), dp(14), dp(20), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /** 未配置时的引导卡：说明 + 去设置按钮。 */
    private fun buildOnboarding(): View {
        val context = context
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(36), dp(20), dp(20))
            addView(TextView(context).apply {
                text = context.getString(R.string.ai_onboard_title)
                setTextSize(15f)
                setTextColor(context.getColor(R.color.text_primary))
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = context.getString(R.string.ai_onboard_body)
                setTextSize(12f)
                setTextColor(context.getColor(R.color.text_secondary))
                setLineSpacing(0f, 1.5f)
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(18))
            })
            addView(TextView(context).apply {
                text = context.getString(R.string.ai_onboard_go_settings)
                setTextSize(14f)
                setTextColor(ThemeAccent.color(context))
                gravity = Gravity.CENTER
                setPadding(dp(22), dp(10), dp(22), dp(10))
                setBackgroundResource(R.drawable.bg_card)
                setOnClickListener {
                    dismiss()
                    openSettings()
                }
            })
        }
    }

    // ---- 状态与数据 ----

    private fun configured(): Boolean = configIssue() == null

    /**
     * 配置缺失原因：null 表示配置完整。
     *
     * 把「未开启 / 没填密钥 / 没选模型」分开报，避免统一提示「AI 未配置」
     * 让用户不知道该改哪一项。
     */
    fun configIssue(): String? {
        if (!settings.aiEnabled()) return context.getString(R.string.ai_error_disabled)
        if (settings.aiApiKey().isNullOrBlank()) return context.getString(R.string.ai_error_no_key)
        if (settings.aiEndpoint().orEmpty().isBlank() ||
            settings.aiModel().orEmpty().isBlank()
        ) {
            return context.getString(R.string.ai_error_no_model)
        }
        return null
    }

    private fun refreshHeader() {
        pageTitleView?.text = (settings.aiModel() ?: context.getString(R.string.ai_no_model))
        updateStatusLine()
    }

    // ---- 模型快捷切换 ----

    /** 缓存的模型列表 JSON；空表示还没拉取过。 */
    private fun cachedModels(): List<String> = runCatching {
        val arr = org.json.JSONArray(settings.aiModelList().orEmpty())
        (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).takeIf { it.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    /** 点模型名：已缓存就直接弹列表，否则拉一次再弹；拉不到就手输。 */
    private fun showModelPicker() {
        if (!configured()) {
            openSettings()
            return
        }
        if (client.busy) {
            Toast.makeText(context, R.string.ai_model_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val cached = cachedModels()
        if (cached.isNotEmpty()) {
            showModelList(cached)
            return
        }
        Toast.makeText(context, R.string.settings_ai_model_loading, Toast.LENGTH_SHORT).show()
        lifecycleOwner.lifecycleScope.launch {
            val models = withContext(Dispatchers.IO) {
                client.listModels(settings.aiEndpoint().orEmpty(), settings.aiApiKey().orEmpty())
            }
            if (!isShowing) return@launch
            if (models.isNullOrEmpty()) {
                showManualModelDialog()
                return@launch
            }
            settings.setAiModelList(org.json.JSONArray(models).toString())
            showModelList(models)
        }
    }

    private fun showModelList(models: List<String>) {
        val current = settings.aiModel().orEmpty()
        val labels = models.map { if (it == current) "● $it" else it }.toTypedArray()
        val options = labels + context.getString(R.string.ai_model_custom)
        android.app.AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.settings_ai_model_pick_title, models.size))
            .setItems(options) { _, which ->
                if (which < models.size) {
                    settings.setAiModel(models[which])
                    refreshHeader()
                } else {
                    showManualModelDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showManualModelDialog() {
        val input = EditText(context).apply {
            setText(settings.aiModel().orEmpty())
            hint = context.getString(R.string.settings_ai_model_hint)
            setSingleLine(true)
        }
        android.app.AlertDialog.Builder(context)
            .setTitle(R.string.ai_model_custom)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    settings.setAiModel(name)
                    refreshHeader()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateStatusLine() {
        val view = statusView ?: return
        val selection = selectionText
        if (!selection.isNullOrBlank()) {
            view.text = context.getString(R.string.ai_status_selection, selection.length)
            return
        }
        when (pageTextState) {
            STATE_IDLE -> view.text = context.getString(R.string.ai_status_loading)
            STATE_LOADING -> view.text = context.getString(R.string.ai_status_loading)
            STATE_READY -> view.text = context.getString(
                R.string.ai_status_ready, pageText?.length ?: 0, pageTitle()
            )
            else -> view.text = context.getString(R.string.ai_status_failed)
        }
    }

    private fun ensurePageText() {
        if (pageTextState == STATE_READY || pageTextState == STATE_LOADING) return
        pageTextState = STATE_LOADING
        updateStatusLine()
        pageTextProvider { text ->
            if (!isShowing) return@pageTextProvider
            if (text.isNullOrBlank()) {
                pageTextState = STATE_FAILED
                pageText = null
            } else {
                pageText = text
                pageTextState = STATE_READY
            }
            panelView?.post { updateStatusLine() }
        }
    }

    // ---- 发送 ----

    private fun sendFreeForm() {
        val text = input?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty() || !configured()) return
        input?.setText("")
        send(text)
    }

    private fun send(question: String) {
        if (client.busy) return
        val endpoint = settings.aiEndpoint().orEmpty()
        val key = settings.aiApiKey().orEmpty()
        val model = settings.aiModel().orEmpty()
        if (endpoint.isBlank() || model.isBlank()) {
            Toast.makeText(context, R.string.ai_error_not_configured, Toast.LENGTH_SHORT).show()
            openSettings()
            return
        }

        appendBubble(question, isUser = true)

        // 组装消息：system + 页正文（首轮）+ 选中文字（划词提问）+ 最近历史 + 本次提问
        val messages = mutableListOf<AiClient.Message>(AiClient.Message("system", systemPrompt()))
        if (!pageText.isNullOrBlank()) {
            messages.add(AiClient.Message("system", "【当前网页正文】\n${clampPageText(pageText!!)}"))
        }
        val selection = selectionText
        if (!selection.isNullOrBlank()) {
            messages.add(AiClient.Message("system", "【用户选中的内容】\n${clampPageText(selection)}"))
        }
        history.forEach { messages.add(it) }
        messages.add(AiClient.Message("user", question))
        // 选中文字用过一次即失效，后续提问回到整页正文模式。
        selectionText = null
        input?.hint = context.getString(R.string.ai_input_hint)
        updateStatusLine()

        setBusy(true)
        // 先建一个空的 AI 气泡，边收边填。
        val bubble = appendStreamingBubble()
        val gen = sessionGen
        streamQuestion = question
        streamText.setLength(0)
        streamBubble = bubble
        lifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            val reply = withContext(Dispatchers.IO) {
                client.chatStream(endpoint, key, model, messages) { delta ->
                    // 增量在 IO 线程到达，交给主线程刷新。
                    // 面板收起也继续累积，重开时恢复显示。
                    lifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                        if (gen != sessionGen) return@launch
                        streamText.append(delta)
                        streamBubble?.updateText(streamText.toString())
                    }
                }
            }
            // 会话已重置（切页/关标签）：结果属于旧会话，丢弃。
            if (gen != sessionGen) return@launch
            if (isShowing) setBusy(false)
            if (reply != null && reply.isNotBlank()) {
                history.add(AiClient.Message("user", question))
                history.add(AiClient.Message("assistant", reply))
                while (history.size > HISTORY_KEEP) history.removeAt(0)
                streamBubble?.finish(reply)
                // 面板已收起：回答完成弹底部浮条提醒，点了直接回到 AI 助手。
                if (!isShowing) onReplyDoneInBackground()
            } else {
                // 没拿到内容：删掉空气泡；有错误就显示（面板收起时留到重开再显示）。
                streamBubble?.discard()
                val err = client.lastError
                if (err != null) {
                    if (isShowing) appendBubble(err, isUser = false, isError = true)
                    else pendingError = err
                }
            }
            streamBubble = null
            streamQuestion = null
            streamText.setLength(0)
        }
    }

    private fun systemPrompt(): String = context.getString(R.string.ai_system_prompt)

    /** 正文超长时保头去尾。 */
    private fun clampPageText(text: String): String =
        if (text.length <= PAGE_TEXT_LIMIT) text
        else text.take(PAGE_HEAD_KEEP) + "\n……（中间内容已省略）……\n" + text.takeLast(PAGE_TAIL_KEEP)

    private fun setBusy(busy: Boolean) {
        val button = sendButton ?: return
        button.text = context.getString(if (busy) R.string.ai_stop else R.string.ai_send)
        if (busy) {
            // 停止态：全不透明 + 主色淡底，一眼看出可点。
            button.isEnabled = true
            button.alpha = 1f
            button.setTypeface(button.typeface, android.graphics.Typeface.NORMAL)
            button.setBackgroundResource(R.drawable.bg_accent_soft)
            button.setPadding(dp(14), dp(8), dp(14), dp(8))
            button.setOnClickListener { client.cancel() }
        } else {
            val has = !input?.text.isNullOrBlank()
            button.isEnabled = has
            button.alpha = if (has) 1f else ALPHA_DISABLED
            button.setTypeface(button.typeface, android.graphics.Typeface.NORMAL)
            button.setBackgroundResource(0)
            button.setPadding(dp(12), dp(8), dp(4), dp(8))
            button.setOnClickListener { sendFreeForm() }
        }
    }

    // ---- 气泡 ----

    private fun appendBubble(text: String, isUser: Boolean, isError: Boolean = false) {
        val flow = chatFlow ?: return
        val context = context
        val bubble = TextView(context).apply {
            // AI 回复走 Markdown 渲染；用户/错误气泡纯文本。
            this.text = if (isUser || isError) text
                else com.sii.browser.core.ai.AiMarkdown.render(
                    text, ThemeAccent.color(context)
                )
            setTextSize(14f)
            setTextColor(
                when {
                    isError -> context.getColor(R.color.danger)
                    isUser -> context.getColor(R.color.text_primary)
                    else -> context.getColor(R.color.text_primary)
                }
            )
            setLineSpacing(0f, 1.45f)
            setPadding(dp(13), dp(10), dp(13), dp(10))
            setTextIsSelectable(!isUser && !isError)
            setBackgroundResource(
                when {
                    isError -> R.drawable.bg_card
                    isUser -> R.drawable.bg_accent_soft
                    else -> R.drawable.bg_card
                }
            )
            // 用户气泡靠右收窄；AI 气泡占满整行（图文长回复更好读）。
            layoutParams = LinearLayout.LayoutParams(
                if (isUser) ViewGroup.LayoutParams.WRAP_CONTENT
                else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                if (isUser) gravity = Gravity.END
            }
            // 非用户气泡：长按复制 / 分享（复制的是 Markdown 原文）
            if (!isUser && !isError) {
                setOnLongClickListener {
                    showReplyActions(text)
                    true
                }
            }
        }
        flow.addView(bubble)
        chatScroll?.post { chatScroll?.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /**
     * 创建一个用于流式显示的 AI 气泡。
     *
     * 流式期间用纯文本追加（Markdown 每次全量重渲染会闪），
     * 结束后 [StreamingBubble.finish] 再切成 Markdown 渲染。
     */
    private fun appendStreamingBubble(): StreamingBubble {
        val flow = chatFlow ?: return StreamingBubble(null)
        val context = context
        val view = TextView(context).apply {
            setTextSize(14f)
            setTextColor(context.getColor(R.color.text_secondary))
            setLineSpacing(0f, 1.45f)
            setPadding(dp(13), dp(10), dp(13), dp(10))
            setBackgroundResource(R.drawable.bg_card)
            // 占位提示，避免等待时看起来像卡住。
            text = context.getString(R.string.ai_thinking)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        flow.addView(view)
        chatScroll?.post { chatScroll?.fullScroll(ScrollView.FOCUS_DOWN) }
        return StreamingBubble(view)
    }

    /** 流式气泡句柄：更新增量文本、结束时切 Markdown、失败时移除。 */
    private inner class StreamingBubble(private val view: TextView?) {
        private var finished = false

        /** 追加增量文本（纯文本显示）。 */
        fun updateText(text: String) {
            val v = view ?: return
            if (finished) return
            v.setTextColor(context.getColor(R.color.text_primary))
            v.text = text
            chatScroll?.post { chatScroll?.fullScroll(ScrollView.FOCUS_DOWN) }
        }

        /** 结束：切换为 Markdown 渲染并挂上长按操作。 */
        fun finish(full: String) {
            val v = view ?: return
            if (finished) return
            finished = true
            v.text = com.sii.browser.core.ai.AiMarkdown.render(full, ThemeAccent.color(context))
            v.setTextIsSelectable(true)
            v.setOnLongClickListener {
                showReplyActions(full)
                true
            }
        }

        /** 失败：移除空气泡。 */
        fun discard() {
            val v = view ?: return
            finished = true
            (v.parent as? ViewGroup)?.removeView(v)
        }
    }

    /** AI 回复长按：复制 / 分享。 */
    private fun showReplyActions(text: String) {
        val items = arrayOf(
            context.getString(R.string.ai_reply_copy),
            context.getString(R.string.ai_reply_share)
        )
        android.app.AlertDialog.Builder(context)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ai_reply", text))
                        Toast.makeText(context, R.string.ai_reply_copied, Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        val share = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .putExtra(android.content.Intent.EXTRA_TEXT, text)
                            .setType("text/plain")
                        context.startActivity(android.content.Intent.createChooser(share, null))
                    }
                }
            }
            .show()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}