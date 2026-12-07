// 戴耳机时优先用耳机的麦克风收音：有线/USB 耳机直接选设备；蓝牙耳机需要临时开
// SCO 通话通道（音质会变差，但只有这个通道能拿到耳机麦），录音结束立刻还原。
package io.github.ccch1mneyyy.dsh_app.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock

internal class HeadsetMic(private val context: Context) {
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var savedMode = AudioManager.MODE_NORMAL
    private var scoActive = false

    /** 选中的耳机麦克风；null 表示没耳机或没拿到，照旧用手机麦。 */
    var device: AudioDeviceInfo? = null
        private set

    fun begin(): AudioDeviceInfo? {
        val am = audio ?: return null
        // 有线/ USB-C 耳机的麦克风可以直接选，不需要改通话模式。
        val wired = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrDefault(emptyArray())
            .firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
        if (wired != null) {
            device = wired
            return wired
        }
        // 蓝牙耳机：先确认系统是否存在 SCO 输入设备，再临时打开 SCO。
        val btInput = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrDefault(emptyArray())
            .firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        if (btInput == null) return null
        savedMode = am.mode
        val opened = runCatching {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.startBluetoothSco()
            // 先把标记置上：后面任何一步失败，restore 都会把 SCO/模式还原，
            // 否则会留下“通话模式+SCO 无连接”，下一次录音全是静音。
            scoActive = true
            am.isBluetoothScoOn = true
            true
        }.getOrDefault(false)
        if (!opened) {
            restore(am)
            return null
        }
        // SCO 真正建立要几百毫秒；设备列表里可能早就列着 SCO，不能只看列表。
        // 等 isBluetoothScoOn 为真再给一点稳定时间，超时就还原并退回手机麦。
        val deadline = SystemClock.uptimeMillis() + 1_800
        var ready = false
        while (SystemClock.uptimeMillis() < deadline) {
            if (runCatching { am.isBluetoothScoOn }.getOrDefault(false)) {
                ready = true
                break
            }
            runCatching { Thread.sleep(80) }
        }
        if (ready) runCatching { Thread.sleep(600) }
        if (!ready) {
            restore(am)
            return null
        }
        val scoDevice = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrDefault(emptyArray())
            .firstOrNull { it.type == btInput.type }
        if (scoDevice == null) {
            restore(am)
            return null
        }
        if (Build.VERSION.SDK_INT >= 31) runCatching { am.setCommunicationDevice(scoDevice) }
        device = scoDevice
        return scoDevice
    }

    fun end() {
        val am = audio ?: return
        restore(am)
    }

    private fun restore(am: AudioManager) {
        if (!scoActive) return
        scoActive = false
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
        }
        runCatching {
            @Suppress("DEPRECATION")
            am.stopBluetoothSco()
            am.isBluetoothScoOn = false
            am.mode = savedMode
        }
        device = null
    }
}
