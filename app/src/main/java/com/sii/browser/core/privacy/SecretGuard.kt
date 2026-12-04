// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.core.privacy

import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.sii.browser.R
import com.sii.browser.di.AppServices

/**
 * 私密书签的统一验证入口。
 *
 * 设计要点（这是被上一轮「清空不用密码」逼出来的）：
 *
 * 1. **密码是唯一的根凭据**，必须设置才能开启加锁。指纹只是快捷方式，
 *    指纹失败/不可用时永远可以退回密码 —— 所以不存在「指纹坏了就打不开」。
 * 2. 所有需要验证的动作都走 [ensure] 一个入口，不各写一份判断。
 * 3. 验证通过后由调用方决定是否 [com.sii.browser.core.privacy.SecretSession.unlock]；
 *    [ensure] 本身只负责「问」和「回答」，不改状态，避免误把一次性验证变成全局解锁。
 */
object SecretGuard {

    /** 密码最短长度。 */
    const val MIN_PASSWORD_LENGTH = 6

    /** 连续错误达到这个次数开始冷却。 */
    private const val MAX_ATTEMPTS = 5

    /** 冷却时长（毫秒）。 */
    private const val COOLDOWN_MS = 30_000L

    /** 错误计数与冷却截止时间（进程内，重启即清）。 */
    private var failedAttempts = 0
    private var cooldownUntil = 0L

    /** 是否已经设置过密码（决定能不能开启加锁）。 */
    fun hasPassword(): Boolean =
        !AppServices.settings.secretPasswordHash().isNullOrBlank()

    /**
     * 私密书签是否处于「有保护」状态。
     *
     * 历史遗留：早期版本允许「只开指纹、不设密码」，升级后 `hasPassword()` 为 false
     * 但数据已经存在。这种情况下 [hasPassword] 为 false 会让各入口行为不一致
     * （私密页直接放行、恢复被拒绝、导出报错文案还用的是导出的），
     * 所以统一用本方法判断「能不能进」。
     */
    fun hasProtection(): Boolean =
        hasPassword() || AppServices.settings.secretFingerprint()

    /** 是否启用了指纹。只有设置过密码才可能为 true。 */
    fun fingerprintEnabled(): Boolean =
        hasPassword() && AppServices.settings.secretFingerprint()

    /**
     * 确保密码已配置。检测到「有保护但没密码」的历史状态时，强制补设一次密码。
     *
     * 三个入口共用：进私密页、恢复私密书签、导出私密书签。
     * 补设成功后 [onReady] 被调用；用户取消则什么都不做。
     */
    fun ensurePasswordConfigured(fragment: Fragment, onReady: () -> Unit) {
        if (hasPassword()) {
            onReady()
            return
        }
        promptSetPassword(fragment, R.string.secret_password_set) { saved ->
            if (!fragment.isAdded || fragment.view == null) return@promptSetPassword
            if (saved) {
                SecretSession.unlock()
                onReady()
            }
        }
    }

    /**
     * 要求验证身份。`onResult(true)` 才允许继续。
     *
     * 流程：启用指纹 → 先弹指纹，失败/取消后退回密码框；未启用指纹 → 直接密码框。
     * 中途用户取消密码框算失败。
     */
    fun ensure(activity: FragmentActivity, titleRes: Int, onResult: (Boolean) -> Unit) {
        if (!hasProtection()) {
            // 完全没有配置保护：属于异常调用，按失败处理而不是放行。
            onResult(false)
            return
        }
        if (!hasPassword()) {
            // 历史状态：只开过指纹、没设密码。指纹本身还能用，但必须能退回密码，
            // 否则指纹模组一出问题就永久进不去 —— 这里直接按失败处理，
            // 由调用方走 ensurePasswordConfigured 引导补设。
            onResult(false)
            return
        }
        val cooldown = cooldownRemaining()
        if (cooldown > 0) {
            toastLong(activity, activity.getString(R.string.secret_cooldown, cooldown))
            onResult(false)
            return
        }
        if (fingerprintEnabled() && BiometricGate.canAuthenticate(activity)) {
            BiometricGate.authenticate(
                activity,
                activity.getString(titleRes),
                // 这个按钮只走 ERROR_NEGATIVE_BUTTON → 我们弹自己的密码框，
                // 验的是自设密码，绝不会触发手机锁屏密码。
                activity.getString(R.string.secret_fingerprint_use_password)
            ) { ok ->
                if (ok) {
                    failedAttempts = 0
                    onResult(true)
                } else {
                    // 指纹失败/取消/不可用：退回密码，这是「指纹只是快捷方式」的关键。
                    showPasswordDialog(activity, titleRes, onResult)
                }
            }
        } else {
            showPasswordDialog(activity, titleRes, onResult)
        }
    }

    /** Fragment 版本：页面已销毁时自动按失败处理。 */
    fun ensure(fragment: Fragment, titleRes: Int, onResult: (Boolean) -> Unit) {
        val activity = fragment.activity ?: return onResult(false)
        ensure(activity, titleRes, onResult)
    }

    /** 设置 / 修改密码：两次输入，长度校验。`onResult(true)` 时密码已写入。 */
    fun promptSetPassword(
        fragment: Fragment,
        titleRes: Int,
        onResult: (Boolean) -> Unit
    ) {
        val context = fragment.requireContext()
        val first = EditText(context).apply {
            hint = context.getString(R.string.secret_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val second = EditText(context).apply {
            hint = context.getString(R.string.secret_password_confirm_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 8), dp(context, 20), 0)
            addView(first)
            addView(second)
            addView(TextView(context).apply {
                text = context.getString(R.string.secret_password_forget_note)
                setTextSize(11.5f)
                setTextColor(context.getColor(R.color.text_secondary))
                setPadding(0, dp(context, 10), 0, 0)
            })
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(titleRes)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> onResult(false) }
            .create()
        // 手动接管确定键：校验不通过时保持对话框打开，避免静默失败后用户以为设置成功了。
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val a = first.text.toString()
                val b = second.text.toString()
                if (a.length < MIN_PASSWORD_LENGTH) {
                    first.error = context.getString(R.string.secret_export_password_short)
                    return@setOnClickListener
                }
                if (a != b) {
                    second.error = context.getString(R.string.secret_password_mismatch)
                    return@setOnClickListener
                }
                // 6 万轮 PBKDF2 放后台线程，避免设置密码时界面卡一下。
                val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                submit.isEnabled = false
                Thread {
                    val record = runCatching { SecretPassword.create(a) }.getOrNull()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        submit.isEnabled = true
                        if (record == null) {
                            toastLong(
                                context, context.getString(R.string.secret_password_failed)
                            )
                            return@post
                        }
                        AppServices.settings.setSecretPasswordHash(record)
                        failedAttempts = 0
                        cooldownUntil = 0L
                        dialog.dismiss()
                        onResult(true)
                    }
                }.start()
            }
        }
        dialog.show()
    }

    /** 校验一次密码（不弹窗，供「输入旧密码改密码」这类内嵌场景用）。 */
    fun checkPassword(password: String): Boolean {
        val ok = SecretPassword.verify(password, AppServices.settings.secretPasswordHash())
        if (!ok) registerFailure()
        return ok
    }

    /** 清空密码与指纹设置（「忘记密码」出口用）。 */
    fun clearAll() {
        AppServices.settings.setSecretPasswordHash(null)
        AppServices.settings.setSecretFingerprint(false)
    }

    // ---- 内部 ----

    private fun showPasswordDialog(
        activity: FragmentActivity,
        titleRes: Int,
        onResult: (Boolean) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onResult(false)
            return
        }
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.secret_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(titleRes)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> onResult(false) }
            .create()
        var cancelled = false
        dialog.setOnCancelListener { cancelled = true }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                val typed = input.text.toString()
                if (typed.isEmpty()) {
                    input.error = activity.getString(R.string.secret_password_hint)
                    return@setOnClickListener
                }
                // 6 万轮 PBKDF2 约 100–300ms：放后台线程，避免输入框卡顿；
                // 期间禁用确定键防止连点重复校验。
                submit.isEnabled = false
                verifyAsync(typed) { ok ->
                    submit.isEnabled = true
                    if (cancelled) return@verifyAsync
                    if (!ok) {
                        val remaining = cooldownRemaining()
                        if (remaining > 0) {
                            dialog.dismiss()
                            toastLong(
                                activity,
                                activity.getString(R.string.secret_cooldown, remaining)
                            )
                            onResult(false)
                        } else {
                            // 密码错就留在框里重试，不要一错就关掉。
                            input.error = activity.getString(R.string.secret_password_wrong)
                        }
                        return@verifyAsync
                    }
                    dialog.dismiss()
                    onResult(true)
                }
            }
        }
        dialog.show()
    }

    /** 后台线程校验密码，结果回主线程。 */
    private fun verifyAsync(password: String, onResult: (Boolean) -> Unit) {
        val hash = AppServices.settings.secretPasswordHash()
        Thread {
            val ok = runCatching { SecretPassword.verify(password, hash) }.getOrDefault(false)
            if (!ok) registerFailure()
            android.os.Handler(android.os.Looper.getMainLooper()).post { onResult(ok) }
        }.start()
    }

    private fun registerFailure() {
        failedAttempts++
        if (failedAttempts >= MAX_ATTEMPTS) {
            cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS
            failedAttempts = 0
        }
    }

    /** 剩余冷却秒数；0 表示可以尝试。 */
    private fun cooldownRemaining(): Int {
        val left = cooldownUntil - System.currentTimeMillis()
        return if (left > 0) ((left + 999) / 1000).toInt() else 0
    }

    private fun toastLong(context: android.content.Context, text: String) {
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun dp(context: android.content.Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}