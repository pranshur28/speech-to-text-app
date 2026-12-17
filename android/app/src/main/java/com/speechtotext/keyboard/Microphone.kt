package com.speechtotext.keyboard

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.Closeable

/** Owned exclusively by the capture thread, including release on early Stop. */
internal interface Microphone : Closeable {
    fun start()
    fun read(frame: ByteArray): Int
}

@SuppressLint("MissingPermission") // Checked in SpeechKeyboardService before starting a session.
internal class AndroidMicrophone : Microphone {
    private val audio: AudioRecord

    init {
        val minimum = AudioRecord.getMinBufferSize(DeepgramProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        audio = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(DeepgramProtocol.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, DeepgramProtocol.CHUNK_BYTES * 4)).build()
    }

    override fun start() {
        check(audio.state == AudioRecord.STATE_INITIALIZED)
        audio.startRecording()
        check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    override fun read(frame: ByteArray) = audio.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)

    override fun close() {
        try {
            if (audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) audio.stop()
        } finally {
            audio.release()
        }
    }
}
