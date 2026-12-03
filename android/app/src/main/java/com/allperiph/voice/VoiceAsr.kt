package com.allperiph.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 语音识别引擎配置与在线识别客户端（issue#173 2026-12-03 批次一）。
 *
 * 报告人诉求：「语音识别输入，希望支持标准接口，希望能支持手动导入本地或者在线 api 接口。
 * 目前的语音识别模型不好用，识别率太低，速度也慢」——现有离线小模型（vosk-model-small-cn）
 * 识别率/速度是模型本身的上限，换引擎是唯一出路。本文件只做两件事：
 *
 *  1. [VoicePrefs]：引擎选择与在线接口配置的存取（SharedPreferences，与
 *     VoiceCaptureActivity 的连败计数同一份偏好文件 `apx_voice`，只存配置不存任何识别内容）；
 *  2. [OnlineAsrEngine]：在线识别——本机录音 → WAV 打头 → 按 OpenAI 语音转写接口的
 *     兼容格式（POST {base}/audio/transcriptions，multipart，字段 file/model）上传，
 *     解析响应 JSON 的 `text` 字段。该格式是事实标准：OpenAI、硅基流动、Groq、
 *     自建 faster-whisper-server 等均兼容，用户填基地址即可。
 *
 * 安全口径：接口密钥只落本机偏好、不进日志；录音是否上传由用户显式选择在线引擎并
 * 首次确认（隐私提示见 VoiceCaptureActivity，确认标记也存 [VoicePrefs]）。
 */

/** 引擎模式与在线接口配置的存取（只存配置，不存任何识别内容） */
object VoicePrefs {

    /** 跟随系统可用性自动分发（默认；与旧版行为一致，零配置零变化） */
    const val MODE_AUTO = 0

    /** 强制系统识别器（不可用时回落离线，与 auto 的回落口径一致） */
    const val MODE_SYSTEM = 1

    /** 强制离线识别（内置 Vosk 语音包） */
    const val MODE_OFFLINE = 2

    /** 在线接口（用户自配的 OpenAI 兼容转写服务） */
    const val MODE_ONLINE = 3

    /** 与 VoiceCaptureActivity 的连败计数共用同一份偏好（同一主题的配置收在一处） */
    private const val PREFS = "apx_voice"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun engineMode(c: Context): Int = p(c).getInt("engine_mode", MODE_AUTO)

    fun setEngineMode(c: Context, mode: Int) {
        p(c).edit().putInt("engine_mode", mode).apply()
    }

    /** 在线接口基地址（如 https://api.example.com/v1）；空 = 未配置 */
    fun endpoint(c: Context): String = p(c).getString("online_endpoint", "").orEmpty()

    /** 接口密钥（Bearer）；可留空（部分自建服务不校验） */
    fun apiKey(c: Context): String = p(c).getString("online_key", "").orEmpty()

    /** 模型名（如 whisper-large-v3）；留空时请求不带 model 字段，由服务端用默认模型 */
    fun model(c: Context): String = p(c).getString("online_model", "").orEmpty()

    /** 三个在线配置项一次写入（设置页保存按钮统一收口） */
    fun setOnlineConfig(c: Context, endpoint: String, apiKey: String, model: String) {
        p(c).edit()
            .putString("online_endpoint", endpoint.trim())
            .putString("online_key", apiKey.trim())
            .putString("online_model", model.trim())
            .apply()
    }

    /** 在线识别的隐私确认标记：首次上传前须用户明确同意，同意一次后不再打扰 */
    fun onlinePrivacyAcked(c: Context): Boolean = p(c).getBoolean("online_privacy_ack", false)

    fun setOnlinePrivacyAcked(c: Context, acked: Boolean) {
        p(c).edit().putBoolean("online_privacy_ack", acked).apply()
    }

    /**
     * 自备导入的离线模型目录名（issue#173 批次二；filesDir 下的目录名，非完整路径）。
     * 空 = 用内置语音包。导入成功即写入，离线识别优先加载它 —— 自备大模型（如中文
     * ~1.3GB）识别率远高于内置小模型，这正是报告人要的「手动导入本地模型」。
     */
    fun customModel(c: Context): String = p(c).getString("custom_model", "").orEmpty()

    fun setCustomModel(c: Context, name: String) {
        p(c).edit().putString("custom_model", name).apply()
    }
}

/**
 * 在线识别引擎：录音（16kHz 单声道 PCM16）→ WAV → multipart 上传 → 解析 text。
 *
 * 用法（均在后台线程）：构造 → [record]（阻塞到用户叫停或 30 秒上限）→
 * [transcribe]（阻塞到拿到文本或抛错）。录音与上传之间由调用方刷新界面状态。
 * 线程安全：[requestStop] 可从主线程调用，其余方法只在调用方的那一个后台线程里跑。
 */
class OnlineAsrEngine(
    private val endpoint: String,
    private val apiKey: String,
    private val modelName: String,
) {

    /** 录音秒数回传（界面倒计时显示）；主线程回调 */
    @Volatile
    var onTick: ((Int) -> Unit)? = null

    /** 用户叫停（结束按钮）；与录音线程解耦，随时可调 */
    @Volatile
    private var stopRequested = false

    /** 录音句柄（cancel 兜底回收用；正常路径在 record 的 finally 里释放） */
    @Volatile
    private var recorder: AudioRecord? = null

    fun requestStop() {
        stopRequested = true
    }

    /** cancel：放弃录音并释放资源（页面销毁等场景的幂等兜底） */
    fun cancel() {
        stopRequested = true
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
    }

    /**
     * 录音到用户叫停或 [MAX_RECORD_MS] 上限，返回完整 PCM（16kHz 单声道 PCM16）。
     * 权限由调用方（VoiceCaptureActivity）先行确认；录音失败抛 IOException。
     */
    fun record(): ByteArray {
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val audio = AudioRecord(
            MediaRecorder.AudioSource.MIC, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, 8192),
        )
        recorder = audio
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        var lastSec = -1
        try {
            audio.startRecording()
            // 逐块读到叫停/超时；elapsed 按累计采样数换算，秒变化才回传（省主线程调度）
            while (!stopRequested) {
                val n = audio.read(chunk, 0, chunk.size)
                if (n < 0) throw IOException("麦克风读取失败")
                if (n > 0) out.write(chunk, 0, n)
                val elapsedMs = out.size() * 1000L / (rate * 2) // PCM16 = 每样本 2 字节
                if (elapsedMs >= MAX_RECORD_MS) break
                val sec = (elapsedMs / 1000).toInt()
                if (sec != lastSec) {
                    lastSec = sec
                    onTick?.invoke(sec)
                }
            }
        } finally {
            runCatching { audio.stop() }
            runCatching { audio.release() }
            recorder = null
        }
        return out.toByteArray()
    }

    /** 上传识别：成功返回文本（可能为空串）；网络/服务端错误抛 IOException 带原因 */
    fun transcribe(pcm: ByteArray): String {
        if (pcm.size < MIN_PCM_BYTES) return "" // 短于 0.5 秒按没说话处理，不上传
        val url = normalizeEndpoint(endpoint)
        val boundary = "apx${System.currentTimeMillis()}"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000 // 上传 + 服务端转写都可能慢，读超时放宽
            doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            // 密钥可留空（自建服务常不校验）：空就不带 Authorization 头
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            conn.outputStream.use { out ->
                // 字段 model：留空则不发（服务端用默认模型）
                if (modelName.isNotBlank()) {
                    writeField(out, boundary, "model", modelName)
                }
                writeFile(out, boundary, "file", "audio.wav", "audio/wav", wav(pcm))
                out.write("--$boundary--\r\n".toByteArray())
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                // 错误响应体常带服务端的 JSON 说明（如 {"error":{"message":...}}），截一段带上
                val body = runCatching { conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) }
                    .getOrNull().orEmpty().take(300)
                throw IOException("HTTP $code${if (body.isBlank()) "" else "：$body"}")
            }
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            // 兼容格式统一返回 {"text": "..."}；个别服务包成 {"segments":[...],"text":...}，同字段可取
            return runCatching { JSONObject(body).optString("text") }.getOrDefault("")
        } finally {
            conn.disconnect()
        }
    }

    /** 基地址自动补全：填 https://host/v1 即可，已写全路径的原样使用 */
    private fun normalizeEndpoint(e: String): String {
        val t = e.trim().trimEnd('/')
        return if (t.endsWith("/audio/transcriptions")) t else "$t/audio/transcriptions"
    }

    /** multipart 文本字段（OpenAI 兼容格式还要求 multipart/form-data，字段名固定） */
    private fun writeField(out: java.io.OutputStream, boundary: String, name: String, value: String) {
        out.write("--$boundary\r\n".toByteArray())
        out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
        out.write("$value\r\n".toByteArray())
    }

    /** multipart 文件字段：WAV 打头（44 字节 RIFF 头 + 原始 PCM），服务端按 audio/wav 解 */
    private fun writeFile(
        out: java.io.OutputStream,
        boundary: String,
        name: String,
        fileName: String,
        mime: String,
        data: ByteArray,
    ) {
        out.write("--$boundary\r\n".toByteArray())
        out.write(
            "Content-Disposition: form-data; name=\"$name\"; filename=\"$fileName\"\r\n".toByteArray(),
        )
        out.write("Content-Type: $mime\r\n\r\n".toByteArray())
        out.write(data)
        out.write("\r\n".toByteArray())
    }

    /** PCM16 单声道 16kHz → WAV（44 字节头；RIFF 尺寸字段按小端写入） */
    private fun wav(pcm: ByteArray): ByteArray {
        val totalLen = pcm.size + 36
        val h = ByteArrayOutputStream(44)
        fun le32(v: Int) = h.write(
            byteArrayOf((v and 0xff).toByte(), (v shr 8 and 0xff).toByte(),
                (v shr 16 and 0xff).toByte(), (v shr 24 and 0xff).toByte()),
        )
        fun le16(v: Int) = h.write(
            byteArrayOf((v and 0xff).toByte(), (v shr 8 and 0xff).toByte()),
        )
        h.write("RIFF".toByteArray()); le32(totalLen); h.write("WAVE".toByteArray())
        h.write("fmt ".toByteArray()); le32(16); le16(1); le16(1)
        le32(16_000); le32(16_000 * 2); le16(2); le16(16)
        h.write("data".toByteArray()); le32(pcm.size)
        h.write(pcm)
        return h.toByteArray()
    }

    companion object {
        /** 单次录音上限（毫秒）：与离线路的自动收束口径一致，防止忘点结束一直录 */
        const val MAX_RECORD_MS = 30_000L

        /** 低于该 PCM 量（≈0.5 秒）视为没说话，直接返回空文本不浪费上传 */
        const val MIN_PCM_BYTES = 16_000 * 2 / 2
    }
}
