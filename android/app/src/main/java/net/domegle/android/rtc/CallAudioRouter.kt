package net.domegle.android.rtc

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi

/** Routes Domegle calls to a connected headset, or to the loudspeaker by default. */
internal class CallAudioRouter(context: Context) {
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var active = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousSpeakerphone = false
    private var previousCommunicationDeviceId: Int? = null
    private var bluetoothScoStarted = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (active) updateRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (active) updateRoute()
        }
    }

    fun start() {
        if (active) return
        active = true
        previousMode = audioManager.mode
        @Suppress("DEPRECATION")
        run { previousSpeakerphone = audioManager.isSpeakerphoneOn }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            previousCommunicationDeviceId = audioManager.communicationDevice?.id
        }

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        updateRoute()
    }

    fun stop() {
        if (!active) return
        active = false
        audioManager.unregisterAudioDeviceCallback(deviceCallback)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val previousDevice = previousCommunicationDeviceId?.let { oldId ->
                audioManager.availableCommunicationDevices.firstOrNull { it.id == oldId }
            }
            if (previousDevice != null) {
                audioManager.setCommunicationDevice(previousDevice)
            } else {
                audioManager.clearCommunicationDevice()
            }
        } else {
            if (bluetoothScoStarted) {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                bluetoothScoStarted = false
            }
            @Suppress("DEPRECATION")
            run { audioManager.isSpeakerphoneOn = previousSpeakerphone }
        }

        audioManager.mode = previousMode
        previousCommunicationDeviceId = null
    }

    private fun updateRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            updateModernRoute()
        } else {
            updateLegacyRoute()
        }
    }

    private fun updateModernRoute() {
        val devices = audioManager.availableCommunicationDevices
        val preferredDevice = devices.firstOrNull { it.type in modernHeadsetTypes() }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

        if (preferredDevice != null) {
            val accepted = audioManager.setCommunicationDevice(preferredDevice)
            if (!accepted) {
                Log.w(TAG, "Android rejected communication route ${preferredDevice.type}")
            }
        } else {
            audioManager.clearCommunicationDevice()
            Log.w(TAG, "No headset or built-in speaker available for call audio")
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun modernHeadsetTypes() = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
    )

    @Suppress("DEPRECATION")
    private fun updateLegacyRoute() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasUsbHeadset = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            outputs.any { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
        val hasWiredHeadset = hasUsbHeadset || outputs.any { it.type in legacyWiredHeadsetTypes }
        val hasBluetoothHeadset = outputs.any { it.type in legacyBluetoothHeadsetTypes }

        when {
            hasWiredHeadset -> {
                if (bluetoothScoStarted) {
                    audioManager.stopBluetoothSco()
                    bluetoothScoStarted = false
                }
                audioManager.isSpeakerphoneOn = false
            }

            hasBluetoothHeadset -> {
                audioManager.isSpeakerphoneOn = false
                if (!bluetoothScoStarted) {
                    audioManager.startBluetoothSco()
                    bluetoothScoStarted = true
                }
            }

            else -> {
                if (bluetoothScoStarted) {
                    audioManager.stopBluetoothSco()
                    bluetoothScoStarted = false
                }
                audioManager.isSpeakerphoneOn = true
            }
        }
    }

    private companion object {
        const val TAG = "CallAudioRouter"

        val legacyWiredHeadsetTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        )

        val legacyBluetoothHeadsetTypes = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        )
    }
}
