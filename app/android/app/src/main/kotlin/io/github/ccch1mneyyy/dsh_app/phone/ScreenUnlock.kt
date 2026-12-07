// 息屏执行任务：用保存的锁屏 PIN 自动亮屏+解锁，任务结束再息屏。
// PIN 用 Android Keystore 的 AES-GCM 加密后存在应用私有 prefs；只在本机解密。
package io.github.ccch1mneyyy.dsh_app.phone

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ScreenUnlock(private val app: Context) {
    private val prefs = app.getSharedPreferences("dsh_phone", Context.MODE_PRIVATE)
    private var keepOn: PowerManager.WakeLock? = null
    private var wokenByUs = false

    val hasPin: Boolean get() = lockedPin() != null
    fun enabled(): Boolean = prefs.getBoolean(K_ENABLED, false) && hasPin

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean(K_ENABLED, on).apply()
    }

    /** 只接受 4~12 位数字；设置时立即加密保存。 */
    fun setPin(pin: String): Boolean {
        val clean = pin.trim()
        if (clean.length !in 4..12 || !clean.all { it.isDigit() }) return false
        val key = secretKey() ?: return false
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString(K_PIN_CT, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(K_PIN_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun clearPin() {
        prefs.edit().remove(K_PIN_CT).remove(K_PIN_IV).putBoolean(K_ENABLED, false).apply()
    }

    fun status(): Map<String, Any?> = mapOf(
        "enabled" to enabled(),
        "hasPin" to hasPin,
    )

    /**
     * 亮屏并解锁；已经亮屏且解锁就直接返回 true。
     * [shell] 负责执行 `input ...` 命令（Shizuku/ADB shell）。
     */
    fun ensureUnlocked(shell: (String) -> Map<String, Any?>): Boolean {
        if (!enabled()) return false
        val km = app.getSystemService(KeyguardManager::class.java) ?: return false
        val pm = app.getSystemService(PowerManager::class.java) ?: return false
        if (pm.isInteractive && !km.isKeyguardLocked) return true
        val wasOff = !pm.isInteractive
        if (wasOff) {
            // 先不用 shell：ACQUIRE_CAUSES_WAKEUP 的屏幕锁能直接把屏点亮，
            // 即使 Shizuku 通道刚断也还能醒屏；醒了再用 shell 输密码。
            acquireScreen(pm)
            SystemClock.sleep(400)
        }
        if (!pm.isInteractive) {
            shell("input keyevent 224") // KEYCODE_WAKEUP
            SystemClock.sleep(500)
        }
        if (km.isKeyguardLocked) {
            // 上滑出密码键盘。
            retryShell(shell, "input swipe 540 2100 540 600 180")
            SystemClock.sleep(600)
        }
        if (!km.isKeyguardLocked) {
            acquireScreen(pm)
            wokenByUs = wasOff
            return true
        }
        val pin = lockedPin() ?: return false
        // 数字键 KEYCODE_0..9 = 7..16，然后回车。
        val codes = pin.map { 7 + (it - '0') }
        retryShell(shell, "input keyevent ${codes.joinToString(" ")}")
        SystemClock.sleep(500)
        retryShell(shell, "input keyevent 66")
        SystemClock.sleep(1_000)
        val unlocked = !km.isKeyguardLocked
        if (unlocked) {
            acquireScreen(pm)
            wokenByUs = wasOff
        }
        return unlocked
    }

    /** 任务结束后：如果是我们点亮的屏幕，就按电源键熄屏；否则只释放屏幕常亮。 */
    fun relockIfWoken(shell: (String) -> Map<String, Any?>) {
        releaseScreen()
        if (!wokenByUs) return
        wokenByUs = false
        runCatching { shell("input keyevent 26") } // KEYCODE_POWER
    }

    /** 通道刚断时第一条命令可能失败：等 400ms 重试一次。 */
    private fun retryShell(shell: (String) -> Map<String, Any?>, command: String) {
        val first = shell(command)
        if (first["ok"] == true || first["started"] == true) return
        SystemClock.sleep(400)
        shell(command)
    }

    private fun acquireScreen(pm: PowerManager) {
        runCatching {
            releaseScreen()
            @Suppress("DEPRECATION")
            keepOn = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "${app.packageName}:screen-unlock",
            ).also {
                it.setReferenceCounted(false)
                it.acquire(5 * 60 * 1000L)
            }
        }
    }

    private fun releaseScreen() {
        runCatching { keepOn?.let { if (it.isHeld) it.release() } }
        keepOn = null
    }

    private fun lockedPin(): String? {
        val ct = prefs.getString(K_PIN_CT, null) ?: return null
        val iv = prefs.getString(K_PIN_IV, null) ?: return null
        val key = secretKey() ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun secretKey(): SecretKey? = try {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
        existing?.secretKey ?: run {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generator.generateKey()
        }
    } catch (_: Throwable) {
        null
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "dsh-screen-unlock-pin"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val K_ENABLED = "screen_unlock_enabled"
        const val K_PIN_CT = "screen_unlock_pin_ct"
        const val K_PIN_IV = "screen_unlock_pin_iv"
    }
}
