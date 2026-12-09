/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.password

import android.content.Context
import android.os.Bundle
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.common.SettingsUiActivity
import kotlin.coroutines.resume

/**
 * BiometricPrompt 桥接。
 *
 * - 设置页里直接在当前 Activity 弹认证框。
 * - 输入法没有 Activity，转由透明 [PasswordAuthActivity] 承载，结果经进程内挂起回调送回。
 *
 * 只做「用户身份认证」，不绑定 Cipher：密钥 B 采用 60 秒有效期的时间型认证，
 * 认证通过后在有效期内直接 `Cipher.init` 即可，不能使用 CryptoObject。
 */
object PasswordBiometricBridge {

    private var activePrompt: BiometricPrompt? = null
    private var pendingIme: kotlinx.coroutines.CancellableContinuation<Boolean>? = null

    fun isAvailable(context: Context): Boolean {
        val manager = BiometricManager.from(context)
        return manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }

    /** 在当前 Activity 上弹认证。不可用或用户取消返回 false。 */
    suspend fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String? = null
    ): Boolean {
        if (!isAvailable(activity)) return false
        val result = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val prompt = BiometricPrompt(
                    activity,
                    ContextCompat.getMainExecutor(activity),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(
                            result: BiometricPrompt.AuthenticationResult
                        ) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence
                        ) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    }
                )
                activePrompt = prompt
                continuation.invokeOnCancellation {
                    runCatching { prompt.cancelAuthentication() }
                    if (activePrompt === prompt) activePrompt = null
                }
                prompt.authenticate(
                    BiometricPrompt.PromptInfo.Builder()
                        .setTitle(title)
                        .apply { subtitle?.let { setSubtitle(it) } }
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                        .setNegativeButtonText(activity.getString(android.R.string.cancel))
                        .setConfirmationRequired(false)
                        .build()
                )
            }
        }
        activePrompt = null
        return result
    }

    /** 输入法内触发：启动透明认证 Activity，等待其结果。 */
    suspend fun authenticateForIme(
        context: Context,
        title: String,
        subtitle: String? = null
    ): Boolean {
        if (!isAvailable(context)) return false
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val accepted = synchronized(this@PasswordBiometricBridge) {
                    if (pendingIme != null) {
                        false
                    } else {
                        pendingIme = continuation
                        true
                    }
                }
                if (!accepted) {
                    continuation.resume(false)
                    return@suspendCancellableCoroutine
                }
                val intent = android.content.Intent(context, PasswordAuthActivity::class.java)
                    // 独立 task：避免把后台的设置页整任务提到前台，认证结束回到原编辑器。
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(PasswordAuthActivity.EXTRA_TITLE, title)
                    .putExtra(PasswordAuthActivity.EXTRA_SUBTITLE, subtitle)
                val started = runCatching { context.startActivity(intent) }.isSuccess
                if (!started) completeIme(false)
                continuation.invokeOnCancellation {
                    synchronized(this@PasswordBiometricBridge) {
                        if (pendingIme === continuation) pendingIme = null
                    }
                }
            }
        }
    }

    internal fun completeIme(success: Boolean) {
        val continuation = synchronized(this) {
            pendingIme.also { pendingIme = null }
        }
        if (continuation?.isActive == true) continuation.resume(success)
    }
}

/**
 * 仅供输入法触发生物认证时使用的透明宿主。
 *
 * 认证完成后立即 finish，并通过 [PasswordBiometricBridge.completeIme] 回传结果。
 */
class PasswordAuthActivity : SettingsUiActivity() {

    override val transparentSettingsWindow: Boolean get() = true

    private var completed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            complete(false)
            finish()
            return
        }
        val title = intent.getStringExtra(EXTRA_TITLE)
            ?: getString(R.string.password_vault_biometric_title)
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE)
        lifecycleScope.launch {
            val ok = PasswordBiometricBridge.authenticate(this@PasswordAuthActivity, title, subtitle)
            complete(ok)
            finish()
        }
    }

    override fun onDestroy() {
        if (!completed) complete(false)
        super.onDestroy()
    }

    private fun complete(success: Boolean) {
        if (completed) return
        completed = true
        PasswordBiometricBridge.completeIme(success)
    }

    companion object {
        const val EXTRA_TITLE = "password_auth_title"
        const val EXTRA_SUBTITLE = "password_auth_subtitle"
    }
}
