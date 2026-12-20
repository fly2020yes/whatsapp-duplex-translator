package com.trade.whatsapptranslator.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicInteger

/**
 * 拦截 USB-C 转 3.5mm 声卡（如 AB17X 等带 CTIA 线控 HID 按键的芯片）因 3.5mm 线缆
 * 直流阻抗拉低麦克风偏置电压而误触发的 KEYCODE_MEDIA_PLAY_PAUSE / HEADSETHOOK 按键，
 * 防止 Android 系统在后台拉起喜马拉雅、QQ 音乐等第三方播放器。
 */
object MediaButtonGuard {
    private const val TAG = "MediaButtonGuard"
    private val refCount = AtomicInteger(0)
    private var mediaSession: MediaSession? = null

    @Synchronized
    fun acquire(context: Context) {
        val count = refCount.incrementAndGet()
        if (mediaSession != null) {
            ensureActiveState()
            return
        }
        runCatching {
            val appCtx = context.applicationContext
            val session = MediaSession(appCtx, "TradeTranslatorMediaGuard")
            @Suppress("DEPRECATION")
            session.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            session.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ke = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (ke != null && ke.repeatCount == 0) {
                        Log.i(
                            TAG,
                            "Swallowed USB/headset media key: code=${ke.keyCode} action=${ke.action} dev=${ke.deviceId}"
                        )
                    }
                    // 返回 true 表示事件已消费，阻断系统转发给喜马拉雅等其他播放器
                    return true
                }

                override fun onPlay() {}
                override fun onPause() {}
                override fun onStop() {}
                override fun onSkipToNext() {}
                override fun onSkipToPrevious() {}
            })
            session.setPlaybackState(buildPlayingState())
            session.isActive = true
            mediaSession = session
            promoteMediaButtonSession()
            Log.i(TAG, "MediaButtonGuard active (refs=$count)")
        }.onFailure { e ->
            Log.w(TAG, "MediaButtonGuard init failed: ${e.message}")
        }
    }

    @Synchronized
    fun release() {
        val count = refCount.decrementAndGet().coerceAtLeast(0)
        if (count > 0) return
        refCount.set(0)
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
        Log.i(TAG, "MediaButtonGuard released")
    }

    fun isBlockedMediaKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_VOICE_ASSIST,
            KeyEvent.KEYCODE_ASSIST -> true
            else -> false
        }
    }

    private fun ensureActiveState() {
        runCatching {
            mediaSession?.let { s ->
                s.setPlaybackState(buildPlayingState())
                if (!s.isActive) s.isActive = true
            }
        }
    }

    private fun buildPlayingState(): PlaybackState {
        return PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS
            )
            .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
            .build()
    }

    /**
     * Android 12+ 的 MediaSessionStack 要求应用最近有过一次 USAGE_MEDIA 播放，
     * 才会把媒体按键接收焦点 (mMediaButtonSession) 切换到本应用。
     * 这里写入一段 30ms 的零幅度静音帧即可无感接管焦点。
     */
    private fun promoteMediaButtonSession() {
        Thread({
            var track: AudioTrack? = null
            runCatching {
                val sr = 16000
                val samples = ShortArray(sr / 30) // ~33ms 零静音
                val minBuf = AudioTrack.getMinBufferSize(
                    sr,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(samples.size * 2)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track?.play()
                track?.write(samples, 0, samples.size)
                Thread.sleep(60)
                track?.stop()
            }.onFailure {
                Log.d(TAG, "silent promote skipped: ${it.message}")
            }
            runCatching { track?.release() }
        }, "MediaGuardPromote").start()
    }
}
