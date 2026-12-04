// SPDX-License-Identifier: LicenseRef-Sii-NC
// Copyright (c) 2026 wanwuwww
package com.sii.browser.core.privacy

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * **只允许指纹/面容，不含 `DEVICE_CREDENTIAL`。**
 *
 * 这是本项目的明确要求：私密书签的凭据是用户自设的密码，不是手机锁屏密码。
 * 一旦把 `DEVICE_CREDENTIAL` 加进允许的验证方式，系统弹窗左下角就会固定出现
 * 「使用密码」——点它输入锁屏密码即可进入，等于绕过了自设密码。
 * 代价是：设备没设锁屏时指纹不可用（`canAuthenticate` 返回失败），
 * 调用方要提示用户先设锁屏，或关闭指纹、改用密码。
 *
 * 指纹失败/取消后由调用方退回自设密码框（见 [SecretGuard.ensure]）。
 *
 * 密码库、私密书签、以及「关闭私密书签加锁」都要验证一次身份。原先这段代码被复制了
 * 两遍（`PasswordFragment.requestUnlock`、`SecretBookmarkFragment.requestUnlock`），
 * 第三处再复制就会开始出现「某处忘了探测可用性」这类不一致，所以统一收在这里。
 *
 * 用法：
 * ```kotlin
 * BiometricGate.authenticate(activity, title, negativeText) { ok ->
 *     if (ok) doSomething() else showPasswordFallback()
 * }
 * ```
 * [negativeText] 是弹窗底部那个按钮的文案（例如「使用密码」）。因为允许的验证方式里
 * 不含 `DEVICE_CREDENTIAL`，`BiometricPrompt` 强制要求设置它，否则构建时直接抛异常；
 * 少写这一行会导致弹窗根本起不来、指纹完全不可用。
 *
 * `ok = false` 同时表示「用户取消」「点了否定按钮」与「本机没有可用的验证方式」，
 * 三种情况调用方都应当退回自设密码框（唯一根凭据），所以不必细分。
 */
object BiometricGate {

    private val PREFERRED: Int = BiometricManager.Authenticators.BIOMETRIC_WEAK

    /** 本机是否可用指纹/面容验证（不弹窗，主线程可安全调用）。 */
    fun canAuthenticate(context: Context): Boolean = runCatching {
        BiometricManager.from(context).canAuthenticate(PREFERRED) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    /**
     * 弹出验证，结果固定回主线程。
     *
     * 不持有任何可变状态：标题按参数传，避免多个页面同时要求验证时互相串台。
     * 页面可能在验证期间被销毁，回调里由调用方自己判 `isAdded / view != null`。
     */
    fun authenticate(
        activity: FragmentActivity,
        title: CharSequence,
        negativeText: CharSequence,
        onResult: (Boolean) -> Unit
    ) {
        if (!canAuthenticate(activity)) {
            onResult(false)
            return
        }
        // 弹窗因机型/配置问题起不来时，不能静默判为「用户取消」——
        // 那样用户会以为操作被拒。这里直接回 false，调用方会退回自设密码框，
        // 所以「用不了指纹至少还能用密码」，不会把人锁在外面。
        val onUnavailable: () -> Unit = { onResult(false) }
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(
                result: BiometricPrompt.AuthenticationResult
            ) {
                onResult(true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                onResult(false)
            }

            // 单次识别失败但系统仍允许重试：不回调，避免调用方误判为「验证失败」而关掉弹窗。
            override fun onAuthenticationFailed() = Unit
        }
        val prompt = runCatching {
            BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback)
        }.getOrNull()
        if (prompt == null) {
            onUnavailable()
            return
        }
        val info = runCatching {
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                // 允许的验证方式里不含 DEVICE_CREDENTIAL，所以**必须**显式给一个
                // 否定按钮，否则 build() 抛 IllegalArgumentException（"Negative button
                // text must be set if device credential is not allowed"）。
                // 这个按钮只触发 ERROR_NEGATIVE_BUTTON，由我们自行处理 ——
                // 它验证的是用户自设的私密书签密码，不是手机锁屏密码。
                .setNegativeButtonText(negativeText)
                .setAllowedAuthenticators(PREFERRED)
                .build()
        }.getOrNull()
        if (info == null) {
            // 构建失败（例如机型不支持纯指纹模式）：不能静默当成「验证失败」，
            // 否则调用方会误以为用户操作了，这里明确回 unavailable 让上层弹密码框。
            onUnavailable()
            return
        }
        if (runCatching { prompt.authenticate(info) }.isFailure) {
            onUnavailable()
        }
    }
}