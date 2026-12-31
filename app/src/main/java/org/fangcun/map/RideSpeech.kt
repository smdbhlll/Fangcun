package org.fangcun.map

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

/** Synthesize silently. Check the actual media route before unmuting each announcement. */
class RideSpeech(private val context: Context, private val status: (String) -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val supported = buildSet {
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        if (Build.VERSION.SDK_INT >= 28) add(AudioDeviceInfo.TYPE_HEARING_AID)
        if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
    }
    private var engine: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var latest = ""
    private var output: File? = null
    private var player: MediaPlayer? = null
    private val unplug = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { stopAudio() }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = checkHeadphones()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.type in supported }) stopAudio()
            checkHeadphones()
        }
    }
    init {
        ContextCompat.registerReceiver(context, unplug, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        audio.registerAudioDeviceCallback(devices, main)
    }
    private fun headphones(): Boolean {
        val outputs = if (Build.VERSION.SDK_INT >= 33) {
            runCatching { audio.getAudioDevicesForAttributes(attributes) }.getOrDefault(emptyList())
        } else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in supported }
        return outputs.isNotEmpty() && outputs.all { it.type in supported }
    }
    private fun checkHeadphones() {
        if (closed) return
        if (Build.VERSION.SDK_INT < 28) {
            status("耳机播报需要 Android 9 或更高版本")
        } else if (!headphones()) {
            status("连接耳机后自动播报")
            stopAudio()
        } else if (engine == null) {
            status("正在准备语音播报")
            engine = TextToSpeech(context) { result -> main.post {
                if (closed) return@post
                val tts = engine ?: return@post
                ready = result == TextToSpeech.SUCCESS && tts.setLanguage(Locale.SIMPLIFIED_CHINESE) >= 0
                if (!ready) {
                    status("系统未提供中文语音")
                    return@post
                }
                tts.setOnUtteranceProgressListener(completed)
                status("耳机播报已开启")
                announce(latest)
            } }
        } else if (ready) status("耳机播报已开启")
    }
    private val completed = object : UtteranceProgressListener() {
        override fun onStart(id: String) = Unit
        override fun onDone(id: String) { main.post { if (output?.name == id) play() } }
        @Deprecated("API 21") override fun onError(id: String) {
            main.post { if (output?.name == id) { stopAudio(); status("语音合成失败") } }
        }
    }
    fun announce(text: String) {
        latest = text
        if (closed || text.isEmpty() || !ready || !headphones()) return
        stopAudio()
        val file = runCatching { File.createTempFile("stop-", ".wav", context.cacheDir) }.getOrNull() ?: return
        output = file
        if (engine?.synthesizeToFile(text, null, file, file.name) != TextToSpeech.SUCCESS) {
            stopAudio()
            status("语音合成失败")
        }
    }
    private fun play() {
        if (Build.VERSION.SDK_INT < 28) return stopAudio()
        val file = output ?: return
        if (closed || !headphones()) return stopAudio()
        val speech = MediaPlayer()
        player = speech
        try {
            speech.setAudioAttributes(attributes)
            speech.setDataSource(file.absolutePath)
            file.delete()
            speech.setVolume(0f, 0f)
            speech.addOnRoutingChangedListener({ if (player === speech && speech.routedDevice?.type !in supported) stopAudio() }, main)
            speech.setOnCompletionListener { if (player === speech) stopAudio() }
            speech.setOnErrorListener { _, _, _ -> if (player === speech) stopAudio(); true }
            speech.setOnPreparedListener {
                if (player !== speech) return@setOnPreparedListener
                speech.start()
                main.postDelayed({
                    if (player !== speech) return@postDelayed
                    if (speech.routedDevice?.type in supported && headphones()) speech.setVolume(1f, 1f)
                    else stopAudio()
                }, 40)
            }
            speech.prepareAsync()
        } catch (_: Exception) {
            stopAudio()
            status("无法播放语音")
        }
    }
    private fun stopAudio() {
        player?.release()
        player = null
        engine?.stop()
        output?.delete()
        output = null
    }
    fun close() {
        closed = true
        context.unregisterReceiver(unplug)
        audio.unregisterAudioDeviceCallback(devices)
        stopAudio()
        engine?.shutdown()
        engine = null
    }
}
