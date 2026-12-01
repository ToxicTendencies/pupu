package app.pupu.watch.desktop

import app.pupu.watch.core.playback.AudioStreamSpec
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * §66 (plan slice6б): system sound on Windows — WASAPI shared-mode **loopback** capture
 * through JNA (`docs/SCREEN-SHARE-PLAN.md`). Loopback records exactly what the audio
 * engine renders, so no driver has to expose a «Stereo Mix» endpoint (§63: as far as the
 * OS allows).
 *
 * Everything runs on one dedicated thread (COM apartment included): default render
 * endpoint → `IAudioClient` initialized with `AUDCLNT_STREAMFLAGS_LOOPBACK` → packets
 * from `IAudioCaptureClient` → downmix to mono → the stream's fixed48 kHz (linear
 * resample when the mix format disagrees) → PCM16 frames handed to [onFrame].
 *
 * COM is reached through raw vtables (JNA `Function` per slot) — the interfaces are
 * plain C++ vtables with `this` as the first argument on x64.
 */
internal class WasapiLoopback(
    private val onFrame: (ShortArray) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    @Volatile
    private var running = false

    /** The stream flag the engine accepted for loopback (diagnostics; usually0x1). */
    @Volatile
    var activeFlag: Int = 0
        private set

    private var thread: Thread? = null

    val active: Boolean
        get() = running

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runCapture() }, "pupu-loopback").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread = null
    }

    private fun runCapture() {
        CoTask.Ole32Raw.INSTANCE.CoInitializeEx(null, 0)
        var enumerator: Pointer? = null
        var device: Pointer? = null
        var client: Pointer? = null
        var capture: Pointer? = null
        var mixFormat: Pointer? = null
        try {
            val enumeratorRef = PointerByReference()
            checkHr(
                CoTask.Ole32Raw.INSTANCE.CoCreateInstance(
                    CoTask.MM_DEVICE_ENUMERATOR, null, CoTask.CLSCTX_INPROC_SERVER,
                    CoTask.IMM_DEVICE_ENUMERATOR, enumeratorRef,
                ),
                "CoCreateInstance(MMDeviceEnumerator)",
            )
            enumerator = enumeratorRef.value

            val deviceRef = PointerByReference()
            checkHr(
                vtable(enumerator!!, 4).invokeInt(arrayOf(enumerator, 0, 0, deviceRef)),
                "GetDefaultAudioEndpoint",
            )
            device = deviceRef.value

            // Diagnostic: is this endpoint really the RENDER default? Loopback is refused
            // with INVALID_STREAM_FLAG on a capture endpoint, so the flow argument matters.
            val endpointId = deviceId(device!!)
            val captureRef = PointerByReference()
            val captureHr = vtable(enumerator, 4).invokeInt(arrayOf(enumerator, 1, 0, captureRef))
            val captureId = if (captureHr >= 0) deviceId(captureRef.value) else "<none>"
            val sameEndpoint = endpointId == captureId

            val clientRef = PointerByReference()
            checkHr(
                vtable(device, 3).invokeInt(arrayOf(device, CoTask.I_AUDIO_CLIENT, CoTask.CLSCTX_INPROC_SERVER, null, clientRef)),
                "Activate(IAudioClient)",
            )
            client = clientRef.value

            val formatRef = PointerByReference()
            checkHr(vtable(client!!, 8).invokeInt(arrayOf(client, formatRef)), "GetMixFormat")
            mixFormat = formatRef.value
            val mix = MixFormat.read(mixFormat!!)

            // The buffer must be a whole multiple of the device period.
            val defaultPeriod = com.sun.jna.Memory(8)
            val minimumPeriod = com.sun.jna.Memory(8)
            checkHr(
                vtable(client, 9).invokeInt(arrayOf(client, defaultPeriod, minimumPeriod)),
                "IAudioClient.GetDevicePeriod",
            )
            val period = defaultPeriod.getLong(0).coerceAtLeast(1L)
            val bufferDuration = ((10_000_000L + period - 1) / period) * period

            // This client only read the format — a successful Initialize can never be
            // repeated on the same one, so every loopback attempt gets a fresh client.
            runCatching { vtable(client, 2).invokeInt(arrayOf(client)) }
            client = null

            val opened = openLoopback(device, mixFormat, bufferDuration, endpointId, captureId)
            client = opened.first
            capture = opened.second
            checkHr(vtable(client, 10).invokeInt(arrayOf(client)), "IAudioClient.Start")

            val packetSize = IntByReference()
            val dataRef = PointerByReference()
            val framesRead = IntByReference()
            val flags = IntByReference()
            val devicePosition = com.sun.jna.Memory(8)
            val qpcPosition = com.sun.jna.Memory(8)
            val converter = Converter(mix)
            val frame = ShortArray(AudioStreamSpec.FRAME_SAMPLES)

            while (running) {
                checkHr(
                    vtable(capture, 5).invokeInt(arrayOf(capture, packetSize)),
                    "GetNextPacketSize",
                )
                if (packetSize.value <= 0) {
                    Thread.sleep(1)
                    continue
                }
                // GetBuffer(ppData, pNumFramesToRead, pdwFlags, pu64DevicePosition, pu64QPCPosition).
                checkHr(
                    vtable(capture, 3).invokeInt(
                        arrayOf(capture, dataRef, framesRead, flags, devicePosition, qpcPosition),
                    ),
                    "IAudioCaptureClient.GetBuffer",
                )
                try {
                    val frames = framesRead.value
                    val silent = (flags.value and CoTask.AUDCLNT_BUFFERFLAGS_SILENT) != 0
                    if (frames > 0) {
                        if (silent || dataRef.value == null) {
                            converter.pushSilence(frames)
                        } else {
                            converter.push(dataRef.value!!, frames)
                        }
                    }
                    while (converter.take(frame)) {
                        if (running) onFrame(frame)
                    }
                } finally {
                    checkHr(vtable(capture, 4).invokeInt(arrayOf(capture, framesRead.value)), "ReleaseBuffer")
                }
            }
        } catch (failure: Throwable) {
            if (running) onStatus("Системный звук недоступен: ${failure.message}")
        } finally {
            runCatching { capture?.let { vtable(it, 2).invokeInt(arrayOf(it)) } }
            runCatching { client?.let { vtable(it, 2).invokeInt(arrayOf(it)) } }
            runCatching { device?.let { vtable(it, 2).invokeInt(arrayOf(it)) } }
            runCatching { enumerator?.let { vtable(it, 2).invokeInt(arrayOf(it)) } }
            runCatching { mixFormat?.let { CoTask.Ole32Raw.INSTANCE.CoTaskMemFree(it) } }
            CoTask.Ole32Raw.INSTANCE.CoUninitialize()
            running = false
        }
    }

    /**
     * A fresh IAudioClient per flag: the canonical LOOPBACK bit first, then every other
     * single bit — some engines answer AUDCLNT_E_INVALID_STREAM_FLAG even for the
     * documented flag, and only GetService(IAudioCaptureClient) proves a real loopback (a
     * plain render client answers AUDCLNT_E_WRONG_ENDPOINT_TYPE there).
     */
    private fun openLoopback(
        device: Pointer,
        mixFormat: Pointer,
        bufferDuration: Long,
        endpointId: String,
        captureId: String,
    ): Pair<Pointer, Pointer> {
        val notes = mutableListOf<String>()
        val flags = intArrayOf(CoTask.AUDCLNT_STREAMFLAGS_LOOPBACK) + IntArray(31) { 1 shl (it + 1) }
        for (flag in flags) {
            val clientRef = PointerByReference()
            val activateHr = vtable(device, 3).invokeInt(
                arrayOf(device, CoTask.I_AUDIO_CLIENT, CoTask.CLSCTX_INPROC_SERVER, null, clientRef),
            )
            if (activateHr < 0) {
                notes += "activate=0x${activateHr.toUInt().toString(16)}"
                break
            }
            val candidate = clientRef.value
            val initHr = vtable(candidate, 3).invokeInt(
                arrayOf(candidate, CoTask.AUDCLNT_SHAREMODE_SHARED, flag, bufferDuration, 0L, mixFormat, null),
            )
            if (initHr >= 0) {
                val serviceRef = PointerByReference()
                val serviceHr = vtable(candidate, 14).invokeInt(
                    arrayOf(candidate, CoTask.I_AUDIO_CAPTURE_CLIENT, serviceRef),
                )
                if (serviceHr >= 0) {
                    activeFlag = flag
                    return candidate to serviceRef.value
                }
                notes += "flag=0x${flag.toUInt().toString(16)} init=ok service=0x${serviceHr.toUInt().toString(16)}"
            } else {
                notes += "flag=0x${flag.toUInt().toString(16)}=0x${initHr.toUInt().toString(16)}"
            }
            runCatching { vtable(candidate, 2).invokeInt(arrayOf(candidate)) }
        }
        throw IllegalStateException(
            "no loopback flag succeeded on $endpointId (captureDefault=$captureId): ${notes.joinToString(", ")}",
        )
    }

    private fun checkHr(hr: Int, what: String) {
        if (hr < 0) throw IllegalStateException("$what failed:0x${hr.toUInt().toString(16)}")
    }

    /** Slot [index] of the object's vtable as a callable JNA function (`this` first). */
    private fun vtable(obj: Pointer, index: Int): Function =
        Function.getFunction(obj.getPointer(0).getPointer((index * Native.POINTER_SIZE).toLong()))

    /** `IMMDevice::GetId` — the endpoint's wide string id (diagnostics). */
    private fun deviceId(device: Pointer): String = runCatching {
        val idRef = PointerByReference()
        val hr = vtable(device, 5).invokeInt(arrayOf(device, idRef))
        if (hr < 0) return@runCatching "<GetId=0x${hr.toUInt().toString(16)}>"
        val id = idRef.value.getWideString(0)
        CoTask.Ole32Raw.INSTANCE.CoTaskMemFree(idRef.value)
        id
    }.getOrDefault("<n/a>")

    /** The shared mode's mix format: float32 (usually) or PCM16, N channels, device rate. */
    private data class MixFormat(val rate: Int, val channels: Int, val bytesPerSample: Int, val float: Boolean) {
        companion object {
            fun read(format: Pointer): MixFormat {
                var tag = format.getShort(0).toInt() and 0xFFFF
                val channels = format.getShort(2).toInt() and 0xFFFF
                val rate = format.getInt(4)
                val bytesPerSample = (format.getShort(14).toInt() and 0xFFFF) / 8
                if (tag == WAVE_FORMAT_EXTENSIBLE) tag = format.getShort(24).toInt() and 0xFFFF
                val float = tag == WAVE_FORMAT_IEEE_FLOAT
                if (!float && tag != WAVE_FORMAT_PCM) {
                    throw IllegalStateException("unsupported mix format tag0x${tag.toString(16)}")
                }
                if (channels < 1 || rate <= 0 || bytesPerSample !in listOf(2, 4)) {
                    throw IllegalStateException("unexpected mix layout: $rate Hz, $channels ch, $bytesPerSample B")
                }
                return MixFormat(rate, channels, bytesPerSample, float)
            }
        }
    }

    /**
     * Packets → mono PCM16 at the stream's rate: channel average, float→short with
     * clamping, and a linear resample when the engine's rate is not the stream's.
     * Output accumulates until the caller takes whole20 ms frames.
     */
    private class Converter(private val mix: MixFormat) {
        private var accumulator = ShortArray(AudioStreamSpec.FRAME_SAMPLES * 8)
        private var accumulated = 0

        // Resampler state (only exercised when mix.rate differs from the stream's).
        private var inputCount = 0
        private var previous = 0f
        private var nextOutputTime = 0.0
        private val step = mix.rate.toDouble() / AudioStreamSpec.SAMPLE_RATE

        fun push(data: Pointer, frames: Int) {
            val frameBytes = mix.channels * mix.bytesPerSample
            for (frame in 0 until frames) {
                var sum = 0f
                val base = frame * frameBytes
                for (channel in 0 until mix.channels) {
                    val offset = (base + channel * mix.bytesPerSample).toLong()
                    sum += if (mix.float) data.getFloat(offset) else data.getShort(offset).toFloat() / 32_768f
                }
                pushSample(sum / mix.channels)
            }
        }

        fun pushSilence(frames: Int) {
            repeat(frames) { pushSample(0f) }
        }

        private fun pushSample(sample: Float) {
            if (mix.rate == AudioStreamSpec.SAMPLE_RATE) {
                emit(sample)
                return
            }
            val index = inputCount
            while (nextOutputTime <= index) {
                val value = if (index == 0) {
                    sample
                } else {
                    val fraction = (nextOutputTime - (index - 1)).toFloat()
                    previous + (sample - previous) * fraction
                }
                emit(value)
                nextOutputTime += step
            }
            previous = sample
            inputCount++
        }

        private fun emit(value: Float) {
            if (accumulated >= accumulator.size) {
                accumulator = accumulator.copyOf(accumulator.size * 2)
            }
            accumulator[accumulated++] = (value * 32_767f).toInt().coerceIn(-32_768, 32_767).toShort()
        }

        /** @return true when [out] was filled with one whole frame. */
        fun take(out: ShortArray): Boolean {
            if (accumulated < out.size) return false
            System.arraycopy(accumulator, 0, out, 0, out.size)
            val rest = accumulated - out.size
            System.arraycopy(accumulator, out.size, accumulator, 0, rest)
            accumulated = rest
            return true
        }
    }

    private companion object {
        const val WAVE_FORMAT_PCM = 0x0001
        const val WAVE_FORMAT_IEEE_FLOAT = 0x0003
        const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE
    }
}

/** The raw COM plumbing (ole32 + the IIDs/CLSIDs of the capture path). */
private object CoTask {
    const val CLSCTX_INPROC_SERVER = 0x17
    const val AUDCLNT_SHAREMODE_SHARED = 0
    const val AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00000001
    const val AUDCLNT_STREAMFLAGS_EVENTCALLBACK = 0x00010000
    const val AUDCLNT_STREAMFLAGS_AUTOCONVERT_PCM = 0x80000000.toInt()
    const val AUDCLNT_BUFFERFLAGS_SILENT = 0x00000002

    /** MMDeviceEnumerator class + the interfaces this path talks to (string form). */
    val MM_DEVICE_ENUMERATOR = guid("BCDE0395-E52F-467C-8E3D-C4579291692E")
    val IMM_DEVICE_ENUMERATOR = guid("A95664D2-9614-4F35-A746-DE8DB63617E6")
    val I_AUDIO_CLIENT = guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2")
    val I_AUDIO_CAPTURE_CLIENT = guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317")

    /** GUID as a native16-byte struct (Data1/Data2/Data3 little-endian, Data4 as bytes). */
    private fun guid(text: String): com.sun.jna.Memory {
        val parts = text.split('-')
        val memory = com.sun.jna.Memory(16)
        memory.setInt(0, parts[0].toLong(16).toInt())
        memory.setShort(4, parts[1].toLong(16).toShort())
        memory.setShort(6, parts[2].toLong(16).toShort())
        val tail = parts[3] + parts[4]
        for (i in 0 until 8) memory.setByte((8 + i).toLong(), tail.substring(i * 2, i * 2 + 2).toLong(16).toByte())
        return memory
    }

    interface Ole32Raw : Library {
        fun CoInitializeEx(pv: Pointer?, dwCoInit: Int): Int
        fun CoCreateInstance(
            rclsid: Pointer,
            pUnkOuter: Pointer?,
            dwClsContext: Int,
            riid: Pointer,
            ppv: PointerByReference,
        ): Int

        fun CoTaskMemFree(pv: Pointer?)
        fun CoUninitialize()

        companion object {
            val INSTANCE: Ole32Raw = Native.load("ole32", Ole32Raw::class.java)
        }
    }
}
