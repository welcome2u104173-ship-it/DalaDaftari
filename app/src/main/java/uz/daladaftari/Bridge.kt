package uz.daladaftari

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Address
import android.location.Geocoder
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.CallLog
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.Os
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Sahifadagi JavaScript bilan telefon imkoniyatlari o'rtasidagi ko'prik (window.Android).
 * Javoblar window.__nb(id, hodisa, ma'lumot) va window.__sp(hodisa, matn) orqali qaytadi.
 */
class Bridge(private val act: MainActivity) {

    @JavascriptInterface
    fun openPersonal() {
        act.runOnUiThread {
            if (act.hasWindowFocus() && !act.isFinishing)
                act.startActivity(android.content.Intent(act, PersonalActivity::class.java))
        }
    }

    private val model by lazy { Generation.getClient() }
    private val jobs = ConcurrentHashMap<String, Job>()
    private val aiLock = Mutex()
    private var speech: SpeechRecognizer? = null
    private var speechLang = "uz-UZ"

    private fun emit(fn: String, vararg args: Any?) {
        val a = JSONArray()
        args.forEach { a.put(it?.toString() ?: "") }
        act.web.post {
            act.web.evaluateJavascript("window.$fn&&window.$fn.apply(null,$a)", null)
        }
    }

    // ---------------- Gemini Nano ----------------

    @JavascriptInterface
    fun aiStatus(id: String) {
        act.lifecycleScope.launch {
            try {
                val s = when (model.checkStatus()) {
                    FeatureStatus.AVAILABLE -> "available"
                    FeatureStatus.DOWNLOADABLE -> "downloadable"
                    FeatureStatus.DOWNLOADING -> "downloading"
                    else -> "unavailable"
                }
                emit("__nb", id, "done", s)
            } catch (e: Exception) {
                emit("__nb", id, "done", "error: ${e.message}")
            }
        }
    }

    @JavascriptInterface
    fun aiDownload(id: String) {
        jobs[id] = act.lifecycleScope.launch {
            try {
                model.download().collect { st ->
                    when (st) {
                        is DownloadStatus.DownloadStarted -> emit("__nb", id, "progress", 0)
                        is DownloadStatus.DownloadProgress -> emit("__nb", id, "progress", st.totalBytesDownloaded)
                        DownloadStatus.DownloadCompleted -> emit("__nb", id, "done", "ok")
                        is DownloadStatus.DownloadFailed -> emit("__nb", id, "error", st.e.message ?: "download")
                    }
                }
            } catch (e: Exception) {
                emit("__nb", id, "error", e.message ?: "download")
            } finally {
                jobs.remove(id)
            }
        }
    }

    /** prompt — matn, imagesJson — data:URL rasmlar massivi (3 tagacha). */
    @JavascriptInterface
    fun aiGenerate(id: String, prompt: String, imagesJson: String) {
        jobs[id] = act.lifecycleScope.launch(Dispatchers.Default) {
            try {
                val text = aiLock.withLock {
                    val imgs = decodeImages(imagesJson)
                    // Helper bitta rasm qabul qiladi — bir nechta rasm bitta kollajga birlashtiriladi
                    val img = collage(imgs)
                    val req = if (img == null) generateContentRequest(TextPart(prompt)) { temperature = 0.2f; topK = 10 }
                    else generateContentRequest(ImagePart(img), TextPart(prompt)) { temperature = 0.2f; topK = 10 }
                    val res = model.generateContent(req)
                    res.candidates.firstOrNull()?.text ?: ""
                }
                emit("__nb", id, "done", text)
            } catch (e: Exception) {
                emit("__nb", id, "error", e.message ?: e.javaClass.simpleName)
            } finally {
                jobs.remove(id)
            }
        }
    }

    @JavascriptInterface
    fun aiCancel(id: String) {
        jobs.remove(id)?.cancel()
    }

    private fun collage(list: List<Bitmap>): Bitmap? {
        if (list.isEmpty()) return null
        if (list.size == 1) return list[0]
        val h = 512
        val scaled = list.map { b -> Bitmap.createScaledBitmap(b, maxOf(1, b.width * h / b.height), h, true) }
        val out = Bitmap.createBitmap(scaled.sumOf { it.width } + 8 * (scaled.size - 1), h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        c.drawColor(android.graphics.Color.WHITE)
        var x = 0f
        scaled.forEach { c.drawBitmap(it, x, 0f, null); x += it.width + 8 }
        return out
    }

    private fun decodeImages(json: String): List<Bitmap> {
        val arr = try { JSONArray(json) } catch (_: Exception) { JSONArray() }
        val out = ArrayList<Bitmap>()
        for (i in 0 until minOf(arr.length(), 3)) {
            try {
                val s = arr.getString(i)
                val bytes = Base64.decode(s.substringAfter(","), Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                val k = 768f / maxOf(bmp.width, bmp.height)
                out += if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
            } catch (_: Exception) {}
        }
        return out
    }

    // ---------------- Ovozni matnga aylantirish ----------------

    @JavascriptInterface
    fun speechStart(lang: String) {
        speechLang = lang.ifBlank { "uz-UZ" }
        act.runOnUiThread {
            if (act.hasPerm(Manifest.permission.RECORD_AUDIO)) startSpeech()
            else act.micPerm.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun onMicPermission(granted: Boolean) {
        if (granted) startSpeech()
        else { emit("__sp", "error", "not_granted"); emit("__sp", "state", "idle") }
    }

    private fun startSpeech() {
        if (!SpeechRecognizer.isRecognitionAvailable(act)) {
            emit("__sp", "error", "unavailable"); emit("__sp", "state", "idle"); return
        }
        val sr = speech ?: SpeechRecognizer.createSpeechRecognizer(act).also { speech = it }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = emit("__sp", "state", "listening")
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) { emit("__sp", "error", error); emit("__sp", "state", "idle") }
            override fun onResults(results: Bundle?) {
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.let { emit("__sp", "final", it) }
                emit("__sp", "state", "idle")
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.let { emit("__sp", "partial", it) }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
        }
        sr.startListening(intent)
    }

    @JavascriptInterface
    fun speechStop() {
        act.runOnUiThread { speech?.stopListening() }
    }

    // ---------------- Diktofon: bitta mikrofondan audio (m4a) + jonli matn ----------------
    // Mikrofonni ilovaning o'zi ochadi: ovoz faylga yoziladi va bir vaqtda quvur (pipe) orqali
    // ovoz tanish xizmatiga beriladi (Android 13+ EXTRA_AUDIO_SOURCE). Natijalar window.__dk ga keladi.

    @Volatile private var dRun = false
    @Volatile private var dPaused = false
    @Volatile private var dCancel = false
    @Volatile private var dTextOk = true
    @Volatile private var dPipeW: ParcelFileDescriptor? = null
    private var dPipeR: ParcelFileDescriptor? = null
    private var dRestarts = 0
    private var dNetErr = 0
    @Volatile private var dRecogEnded: CountDownLatch? = null
    private val dText = StringBuilder()
    private val dQueue = ArrayBlockingQueue<ByteArray>(80) // ~8 s; tanish xizmati sekinlashsa ham audio yozuvi to'xtamaydi

    @JavascriptInterface
    fun dictStart(lang: String) {
        speechLang = lang.ifBlank { "uz-UZ" }
        act.runOnUiThread {
            if (act.hasPerm(Manifest.permission.RECORD_AUDIO)) startDict()
            else act.askPerms(arrayOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) startDict() else emit("__dk", "error", "not_granted") }
        }
    }

    @JavascriptInterface
    fun dictPause(p: Boolean) { dPaused = p }

    /** false — faqat audio (ovoz tanish xizmati mikrofonni band qilmasin). */
    @Volatile private var dTextWanted = true
    @JavascriptInterface
    fun dictMode(text: Boolean) { dTextWanted = text }

    @JavascriptInterface
    fun dictStop(cancel: Boolean) { dCancel = cancel; dRun = false }

    @SuppressLint("MissingPermission")
    private fun startDict() {
        if (dRun) return
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, 6400))
        } catch (_: Exception) { null }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) { rec?.release(); emit("__dk", "error", "mic"); return }
        val dir = File(act.cacheDir, "dict").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val out = File(dir, "ovoz_${System.currentTimeMillis()}.m4a")
        val enc = try { AacEnc(out, rate) } catch (_: Exception) { rec.release(); emit("__dk", "error", "encoder"); return }
        synchronized(dText) { dText.setLength(0) }
        dRun = true; dPaused = false; dCancel = false; dTextOk = dTextWanted; dRestarts = 0; dNetErr = 0
        dRecogEnded = CountDownLatch(1)
        try { rec.startRecording() } catch (_: Exception) { dRun = false; rec.release(); enc.finish(); emit("__dk", "error", "mic"); return }
        startRecog()
        emit("__dk", "start", "")
        dQueue.clear()
        Thread {
            while (dRun) {
                val b = try { dQueue.poll(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null } ?: continue
                val w = dPipeW ?: continue
                try { Os.write(w.fileDescriptor, b, 0, b.size) } catch (_: Exception) {}
            }
        }.start()
        Thread {
            val buf = ByteArray(3200) // 100 ms
            var samples = 0L
            var lastLvl = 0L
            var maxPk = 0
            try {
                while (dRun) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0 || dPaused) continue
                    enc.feed(buf, n)
                    samples += n / 2
                    if (dTextOk) dQueue.offer(buf.copyOf(n))
                    val now = System.currentTimeMillis()
                    if (now - lastLvl > 90) {
                        lastLvl = now
                        var pk = 0; var i = 0
                        while (i + 1 < n) { val v = abs((buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)); if (v > pk) pk = v; i += 2 }
                        if (pk > maxPk) maxPk = pk
                        emit("__dk", "level", pk / 32768.0)
                    }
                }
            } catch (_: Exception) {}
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            enc.finish()
            try { dPipeW?.close() } catch (_: Exception) {}
            dPipeW = null
            if (!dCancel && dTextOk) try { dRecogEnded?.await(4, TimeUnit.SECONDS) } catch (_: Exception) {}
            act.runOnUiThread { try { speech?.cancel() } catch (_: Exception) {}; try { dPipeR?.close() } catch (_: Exception) {}; dPipeR = null }
            if (dCancel || samples < rate / 2 || !out.exists()) { out.delete(); emit("__dk", "cancel", ""); return@Thread }
            try {
                val data = "data:audio/mp4;base64," + Base64.encodeToString(out.readBytes(), Base64.NO_WRAP)
                val txt = synchronized(dText) { dText.toString().trim() }
                emit("__dk", "done", JSONObject().put("data", data).put("dur", samples / rate).put("text", txt).put("peak", maxPk / 32768.0).toString())
            } catch (e: Throwable) { emit("__dk", "error", "save") }
            out.delete()
        }.apply { priority = Thread.MAX_PRIORITY }.start()
    }

    /** Tanish xizmati uchun yangi quvur (har bir sessiyaga alohida). */
    private fun newPipe(): ParcelFileDescriptor {
        val p = ParcelFileDescriptor.createPipe()
        val oldW = dPipeW; dPipeW = p[1]
        try { oldW?.close() } catch (_: Exception) {}
        try { dPipeR?.close() } catch (_: Exception) {}
        dPipeR = p[0]
        return p[0]
    }

    private fun startRecog() {
        if (!dRun || !dTextOk) { dRecogEnded?.countDown(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(act)) { dTextOk = false; emit("__dk", "notext", "unavailable"); dRecogEnded?.countDown(); return }
        val sr = speech ?: SpeechRecognizer.createSpeechRecognizer(act).also { speech = it }
        val src = try { newPipe() } catch (_: Exception) { dTextOk = false; emit("__dk", "notext", "pipe"); dRecogEnded?.countDown(); return }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { dNetErr = 0 }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {
                b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { emit("__dk", "partial", it) }
            }
            override fun onSegmentResults(segmentResults: Bundle) { fin(segmentResults) }
            override fun onEndOfSegmentedSession() { next(0) }
            override fun onResults(results: Bundle?) { fin(results); next(0) }
            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> next(error)
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                        if (++dNetErr >= 3 && dRun) { dTextOk = false; emit("__dk", "notext", error); dRecogEnded?.countDown() } else next(error)
                    else -> { if (dRun) { dTextOk = false; emit("__dk", "notext", error) }; dRecogEnded?.countDown() }
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            private fun fin(b: Bundle?) {
                b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    synchronized(dText) { dText.append(it).append(' ') }
                    emit("__dk", "final", it)
                }
            }
            private fun next(err: Int) {
                if (dRun && dTextOk && dRestarts++ < 300) {
                    val wait = if (err == 0 || err == SpeechRecognizer.ERROR_NO_MATCH || err == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) 30L else 700L
                    act.window.decorView.postDelayed({ startRecog() }, wait)
                } else dRecogEnded?.countDown()
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, src)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        try { sr.startListening(intent) } catch (_: Exception) { dTextOk = false; emit("__dk", "notext", "start"); dRecogEnded?.countDown() }
    }

    // ---------------- Boshqa AI ilovalariga yuborish ----------------

    /** Savol matni va rasmlarni GPT, Claude, Gemini kabi ilovalarga yuboradi (Android ulashish oynasi orqali). */
    @JavascriptInterface
    fun shareToAi(text: String, imagesJson: String) {
        val dir = File(act.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val arr = try { JSONArray(imagesJson) } catch (_: Exception) { JSONArray() }
        val uris = ArrayList<Uri>()
        for (i in 0 until minOf(arr.length(), 8)) {
            try {
                val bytes = Base64.decode(arr.getString(i).substringAfter(","), Base64.DEFAULT)
                val f = File(dir, "rasm_${i + 1}.jpg")
                f.writeBytes(bytes)
                uris += FileProvider.getUriForFile(act, act.packageName + ".files", f)
            } catch (_: Exception) {}
        }
        val send = when {
            uris.isEmpty() -> Intent(Intent.ACTION_SEND).apply { type = "text/plain" }
            uris.size == 1 -> Intent(Intent.ACTION_SEND).apply { type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uris[0]) }
            else -> Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "image/jpeg"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) }
        }
        send.putExtra(Intent.EXTRA_TEXT, text)
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (uris.isNotEmpty()) {
            val clip = ClipData.newUri(act.contentResolver, "rasm", uris[0])
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            send.clipData = clip
        }
        act.runOnUiThread {
            // Ba'zi AI ilovalari rasm bilan birga matnni qabul qilmaydi — shuning uchun matn xotiraga ham ko'chiriladi
            act.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("AI savol", text))
            try {
                act.startActivity(Intent.createChooser(send, "AI ilovasini tanlang").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: Exception) {}
        }
    }

    // ---------------- Buyurtmachi bilan qo'ng'iroqlar ----------------
    // Suhbatni Samsung Phone ilovasi yozadi (Avto yozish → Muayyan raqamlar).
    // Bu yerda qo'ng'iroqlar jurnalidan buyurtmachi raqami bo'yicha qo'ng'iroqlar topiladi
    // va vaqti mos kelgan Samsung yozuvi (Recordings/Call) biriktiriladi.

    private val callPerms = arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_MEDIA_AUDIO)

    @JavascriptInterface
    fun hasCallPerms(): Boolean = callPerms.all { act.hasPerm(it) }

    @JavascriptInterface
    fun askCallPerms(id: String) {
        act.runOnUiThread { act.askPerms(callPerms) { ok -> emit("__nb", id, "done", if (ok) "1" else "0") } }
    }

    @JavascriptInterface
    fun openAppSettings() {
        act.runOnUiThread {
            try {
                act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + act.packageName)))
            } catch (_: Exception) {}
        }
    }

    private fun tail(s: String) = s.filter { it.isDigit() }.takeLast(9)
    private fun recUri(id: Long) = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

    /** numbersJson — buyurtmachi raqamlari, sinceMs — shu vaqtdan keyingi qo'ng'iroqlar. Natija: JSON massiv. */
    @JavascriptInterface
    fun callsFor(numbersJson: String, sinceMs: String): String {
        if (!hasCallPerms()) return "[]"
        val arr = try { JSONArray(numbersJson) } catch (_: Exception) { JSONArray() }
        val nums = (0 until arr.length()).map { tail(arr.getString(it)) }.filter { it.length >= 7 }.toSet()
        if (nums.isEmpty()) return "[]"
        val since = sinceMs.toLongOrNull() ?: 0L

        class Rec(val id: Long, val name: String, val time: Long)
        val recs = ArrayList<Rec>()
        try {
            act.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATE_MODIFIED),
                MediaStore.Audio.Media.RELATIVE_PATH + " LIKE ?", arrayOf("%Call%"), null
            )?.use { c -> while (c.moveToNext()) recs += Rec(c.getLong(0), c.getString(1) ?: "", c.getLong(2) * 1000) }
        } catch (_: Exception) {}

        val out = JSONArray()
        try {
            act.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE),
                CallLog.Calls.DATE + " > ?", arrayOf(since.toString()), CallLog.Calls.DATE + " DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val num = c.getString(0) ?: continue
                    val t = tail(num)
                    if (t !in nums) continue
                    val date = c.getLong(1)
                    val dur = c.getLong(2)
                    val end = date + dur * 1000
                    val rec = if (dur > 0) recs.filter { it.time in (date - 5000)..(end + 180000) }
                        .minByOrNull { kotlin.math.abs(it.time - end) } else null
                    out.put(JSONObject().apply {
                        put("number", num); put("tail", t); put("date", date); put("dur", dur)
                        put("type", when (c.getInt(3)) {
                            CallLog.Calls.INCOMING_TYPE -> "in"
                            CallLog.Calls.OUTGOING_TYPE -> "out"
                            CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> "missed"
                            else -> "other"
                        })
                        if (rec != null) { put("recId", rec.id); put("recName", rec.name) }
                    })
                }
            }
        } catch (_: Exception) {}
        return out.toString()
    }

    @JavascriptInterface
    fun playRec(recId: String) {
        val u = recUri(recId.toLongOrNull() ?: return)
        act.runOnUiThread {
            try {
                act.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: Exception) {}
        }
    }

    /** Suhbat audiosini matnga aylantirish uchun AI ilovasiga (Gemini, ChatGPT…) yuboradi. */
    @JavascriptInterface
    fun shareRecToAi(recId: String, name: String, text: String) {
        val id = recId.toLongOrNull() ?: return
        try {
            val dir = File(act.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").ifBlank { "suhbat.m4a" }
            val f = File(dir, safe)
            act.contentResolver.openInputStream(recUri(id))?.use { inp -> f.outputStream().use { inp.copyTo(it) } }
            val u = FileProvider.getUriForFile(act, act.packageName + ".files", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "audio/*"
                putExtra(Intent.EXTRA_STREAM, u)
                putExtra(Intent.EXTRA_TEXT, text)
                clipData = ClipData.newUri(act.contentResolver, "suhbat", u)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            act.runOnUiThread {
                act.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("AI savol", text))
                try {
                    act.startActivity(Intent.createChooser(send, "AI ilovasini tanlang (Gemini tavsiya etiladi)").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun readClipboard(): String = try {
        act.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(act)?.toString() ?: ""
    } catch (_: Exception) { "" }

    /** Raqamni telefon ilovasida ochadi (qo'ng'iroqni foydalanuvchi o'zi bosadi). */
    @JavascriptInterface
    fun dial(number: String) {
        act.runOnUiThread {
            try { act.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))) } catch (_: Exception) {}
        }
    }

    // ---------------- Telegram va boshqa ilovalardan ulashilgan ma'lumot ----------------

    @Volatile private var pendingShare: String? = null

    fun receiveShare(text: String, uris: List<Uri>) {
        act.lifecycleScope.launch(Dispatchers.IO) {
            val images = JSONArray()
            val audios = JSONArray()
            val files = JSONArray()
            var skipped = 0
            for (u in uris.take(20)) {
                try {
                    val cr = act.contentResolver
                    var name = "fayl"
                    cr.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
                    val mime = cr.getType(u) ?: ""
                    val low = name.lowercase()
                    val isAudio = mime.startsWith("audio/") || mime == "application/ogg" ||
                        listOf(".ogg", ".oga", ".opus", ".m4a", ".mp3", ".wav", ".aac", ".amr").any { low.endsWith(it) }
                    when {
                        mime.startsWith("image/") -> {
                            val bytes = cr.openInputStream(u)?.use { it.readBytes() } ?: continue
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: run { skipped++; null } ?: continue
                            val k = 1280f / maxOf(bmp.width, bmp.height)
                            val sc = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
                            val out = ByteArrayOutputStream()
                            sc.compress(Bitmap.CompressFormat.JPEG, 80, out)
                            images.put("data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                        }
                        isAudio -> {
                            val bytes = cr.openInputStream(u)?.use { it.readBytes() } ?: continue
                            if (bytes.size > 20 * 1024 * 1024) { skipped++; continue }
                            val m = if (mime.startsWith("audio/")) mime else if (low.endsWith(".mp3")) "audio/mpeg" else if (low.endsWith(".m4a")) "audio/mp4" else "audio/ogg"
                            audios.put(JSONObject().apply {
                                put("name", name); put("mime", m)
                                put("data", "data:$m;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
                            })
                        }
                        else -> {
                            // PDF, hujjat, video va boshqa fayllar (25 MB gacha)
                            var size = -1L
                            cr.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst() && !c.isNull(0)) size = c.getLong(0) }
                            if (size > 25L * 1024 * 1024) { skipped++; continue }
                            val bytes = cr.openInputStream(u)?.use { it.readBytes() } ?: continue
                            if (bytes.size > 25 * 1024 * 1024) { skipped++; continue }
                            val m = mime.ifBlank { "application/octet-stream" }
                            files.put(JSONObject().apply {
                                put("name", name); put("mime", m); put("size", bytes.size)
                                put("data", "data:$m;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
                            })
                        }
                    }
                } catch (_: Exception) { skipped++ }
            }
            if (text.isBlank() && images.length() == 0 && audios.length() == 0 && files.length() == 0 && skipped == 0) return@launch
            pendingShare = JSONObject().apply {
                put("text", text); put("images", images); put("audios", audios); put("files", files); put("skipped", skipped)
            }.toString()
            emit("__share")
        }
    }

    // ---------------- Obyekt yaqinida eslatma (geozona) ----------------

    @Volatile private var pendingOpen: String? = null

    fun openFromNotif(id: String) { pendingOpen = id; emit("__open") }

    @JavascriptInterface
    fun takeOpen(): String { val s = pendingOpen ?: return ""; pendingOpen = null; return s }

    /** Kontaktlardan raqam tanlash → {"name","num"} */
    @JavascriptInterface
    fun pickContact(id: String) {
        act.runOnUiThread { act.pickPhone { name, num -> emit("__nb", id, "done", JSONObject().put("name", name).put("num", num).toString()) } }
    }

    @JavascriptInterface
    fun officeWifi(action: String, name: String): String =
        OfficeWifi.configure(act.applicationContext, action, name)

    @JavascriptInterface
    fun geoStatus(): String = JSONObject()
        .put("fine", act.hasPerm(Manifest.permission.ACCESS_FINE_LOCATION))
        .put("bg", act.hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        .put("notif", act.hasPerm(Manifest.permission.POST_NOTIFICATIONS))
        .toString()

    /** Ruxsatlar ketma-ket: joylashuv → bildirishnoma → fondagi joylashuv («Har doim ruxsat berish»). */
    @JavascriptInterface
    fun geoPerms(id: String) {
        act.runOnUiThread {
            val done = { emit("__nb", id, "done", geoStatus()) }
            val bg = {
                if (act.hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) done()
                else act.askPerms(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) { done() }
            }
            val notif = {
                if (act.hasPerm(Manifest.permission.POST_NOTIFICATIONS)) bg()
                else act.askPerms(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) { bg() }
            }
            if (act.hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) notif()
            else act.askPerms(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) {
                if (act.hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) notif() else done()
            }
        }
    }

    // ---------------- Kompyuterga yig'ish (Ish jadvali, Wi‑Fi) ----------------
    private fun pcHook() {
        if (PcSync.onChange == null) PcSync.onChange = { emit("__pc") }
        PcSync.onPoke = { task, title, section -> emit("__pcPoke", task, title, section) }
        PcSync.startServer(act)
    }

    @JavascriptInterface
    fun pcState(): String { pcHook(); return PcSync.state(act) }

    @JavascriptInterface
    fun pcFind(id: String) {
        pcHook()
        Thread { try { emit("__nb", id, "done", PcSync.find(act).toString()) } catch (e: Exception) { emit("__nb", id, "error", e.message ?: e.javaClass.simpleName) } }.start()
    }

    @JavascriptInterface
    fun pcPair(id: String, ip: String) { pcHook(); Thread { emit("__nb", id, "done", PcSync.pair(act, ip).toString()) }.start() }

    @JavascriptInterface
    fun pcTasks(id: String) {
        Thread { try { emit("__nb", id, "done", PcSync.tasks(act)) } catch (e: Exception) { emit("__nb", id, "error", e.message ?: "Xato") } }.start()
    }

    @JavascriptInterface
    fun pcPush(recId: String, json: String) { pcHook(); PcSync.push(act, recId, json) }

    @JavascriptInterface
    fun pcCall(id: String, method: String, path: String, body: String) {
        Thread { try { emit("__nb", id, "done", PcSync.call(act, method, path, body)) } catch (e: Exception) { emit("__nb", id, "error", e.message ?: "Xato") } }.start()
    }

    @JavascriptInterface
    fun pcKick() { pcHook(); PcSync.kick(act) }

    @JavascriptInterface
    fun pcUnpair() { PcSync.unpair(act) }

    /** Uchrashuv eslatmalari: [{id,notifyAt,at,title,text,tel,lat,lng}] — saqlaydi va signallarni qayta o'rnatadi. */
    @JavascriptInterface
    fun setMeetings(json: String): String {
        Meet.save(act, json)
        return Meet.schedule(act)
    }

    /** Bildirishnomaga ruxsat so'rash → "1" / "0". */
    @JavascriptInterface
    fun notifPerm(id: String) {
        act.runOnUiThread {
            val p = Manifest.permission.POST_NOTIFICATIONS
            if (act.hasPerm(p)) emit("__nb", id, "done", "1")
            else act.askPerms(arrayOf(p)) { emit("__nb", id, "done", if (act.hasPerm(p)) "1" else "0") }
        }
    }

    /** JSON: {on, r, items:[{id,title,lat,lng,text}]} — saqlaydi va geozonalarni qayta o'rnatadi. */
    @JavascriptInterface
    fun setGeofences(json: String): String {
        GeoFence.save(act, json)
        return GeoFence.register(act)
    }

    /** Sahifa kutilayotgan ulashilgan ma'lumotni oladi (bir marta). */
    @JavascriptInterface
    fun takeShared(): String {
        val s = pendingShare ?: return ""
        pendingShare = null
        return s
    }

    /** data:URL ko'rinishidagi audio (masalan, Telegram ovozli xabari)ni AI ilovasiga yuboradi. */
    /** data:URL audioni telefonning o'z pleyerida ochadi. */
    @JavascriptInterface
    fun playData(dataUrl: String, name: String) {
        try {
            val mime = dataUrl.substringAfter("data:").substringBefore(";").ifBlank { "audio/*" }
            val dir = File(act.cacheDir, "share").apply { mkdirs() }
            val f = File(dir, "tinglash_" + name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").ifBlank { "ovoz.m4a" })
            f.writeBytes(Base64.decode(dataUrl.substringAfter(","), Base64.DEFAULT))
            val u = FileProvider.getUriForFile(act, act.packageName + ".files", f)
            act.runOnUiThread {
                try { act.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun shareDataToAi(dataUrl: String, name: String, text: String) {
        try {
            val mime = dataUrl.substringAfter("data:").substringBefore(";").ifBlank { "audio/*" }
            val dir = File(act.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").ifBlank { "ovozli_xabar.ogg" }
            val f = File(dir, safe)
            f.writeBytes(Base64.decode(dataUrl.substringAfter(","), Base64.DEFAULT))
            val u = FileProvider.getUriForFile(act, act.packageName + ".files", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, u)
                putExtra(Intent.EXTRA_TEXT, text)
                clipData = ClipData.newUri(act.contentResolver, "audio", u)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            act.runOnUiThread {
                act.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("AI savol", text))
                try {
                    act.startActivity(Intent.createChooser(send, "AI ilovasini tanlang (Gemini tavsiya etiladi)").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    // ---------------- Avtomatik yangilanish (GitHub Releases) ----------------

    private val repo = "welcome2u104173-ship-it/DalaDaftari"

    @JavascriptInterface
    fun appVersion(): Int = try {
        act.packageManager.getPackageInfo(act.packageName, 0).longVersionCode.toInt()
    } catch (_: Exception) { 0 }

    /** GPS → taxminiy manzil (telefonning Google geokoderi, internet kerak). */
    @JavascriptInterface
    fun geocode(id: String, lat: String, lng: String) {
        val la = lat.toDoubleOrNull(); val lo = lng.toDoubleOrNull()
        if (la == null || lo == null || !Geocoder.isPresent()) { emit("__nb", id, "error", "geocoder"); return }
        try {
            Geocoder(act, Locale.forLanguageTag("uz-UZ")).getFromLocation(la, lo, 1, object : Geocoder.GeocodeListener {
                override fun onGeocode(list: MutableList<Address>) {
                    val a = list.firstOrNull()
                    val line = a?.getAddressLine(0)
                        ?: listOfNotNull(a?.adminArea, a?.subAdminArea, a?.locality, a?.thoroughfare, a?.featureName).distinct().joinToString(", ")
                    emit("__nb", id, "done", line.replace(Regex(",?\\s*\\d{6}"), "").trim().trimEnd(','))
                }
                override fun onError(errorMessage: String?) { emit("__nb", id, "error", errorMessage ?: "geocode") }
            })
        } catch (e: Exception) { emit("__nb", id, "error", e.message ?: "geocode") }
    }

    /** GitHub'dagi oxirgi versiyani tekshiradi. Natija: {latest, current, url, tag}. */
    @JavascriptInterface
    fun checkUpdate(id: String) {
        act.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val c = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000; readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val tag = j.optString("tag_name")
                val latest = tag.substringAfterLast('.').toIntOrNull() ?: 0
                var url = ""
                val assets = j.optJSONArray("assets") ?: JSONArray()
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
                }
                emit("__nb", id, "done", JSONObject().apply {
                    put("latest", latest); put("current", appVersion()); put("url", url); put("tag", tag)
                }.toString())
            } catch (e: Exception) {
                emit("__nb", id, "error", e.message ?: "network")
            }
        }
    }

    /** Yangi APK'ni yuklab oladi va Android o'rnatish oynasini ochadi (foydalanuvchi «Обновить»ni bosadi). */
    @JavascriptInterface
    fun installUpdate(id: String, url: String) {
        if (!url.startsWith("https://github.com/$repo/releases/download/")) { emit("__nb", id, "error", "url"); return }
        jobs[id] = act.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val dir = File(act.cacheDir, "update").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val f = File(dir, "DalaDaftari.apk")
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true; connectTimeout = 15000; readTimeout = 30000
                }
                val total = c.contentLengthLong
                c.inputStream.use { inp ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var last = 0L
                        while (true) {
                            val r = inp.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                            done += r
                            if (done - last > 512 * 1024) {
                                last = done
                                emit("__nb", id, "progress", if (total > 0) done * 100 / total else -1)
                            }
                        }
                    }
                }
                act.runOnUiThread {
                    if (!act.packageManager.canRequestPackageInstalls()) {
                        try {
                            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
                        } catch (_: Exception) {}
                        emit("__nb", id, "done", "perm")
                    } else {
                        try {
                            val u = FileProvider.getUriForFile(act, act.packageName + ".files", f)
                            act.startActivity(
                                Intent(Intent.ACTION_VIEW).setDataAndType(u, "application/vnd.android.package-archive")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            emit("__nb", id, "done", "ok")
                        } catch (e: Exception) {
                            emit("__nb", id, "error", e.message ?: "install")
                        }
                    }
                }
            } catch (e: Exception) {
                emit("__nb", id, "error", e.message ?: "download")
            } finally {
                jobs.remove(id)
            }
        }
    }

    // ---------------- Navigatsiya ----------------

    /** Telefondagi navigator ilovalaridan birini tanlab, obyektga yo'l ochadi. */
    /** Qisqa xarita havolasini (maps.app.goo.gl, yandex.../-/...) ochib, yakuniy manzil va sahifa boshini qaytaradi. */
    @JavascriptInterface
    fun resolveUrl(id: String, url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) { emit("__nb", id, "error", "url"); return }
        act.lifecycleScope.launch(Dispatchers.IO) {
            try {
                var u = url
                var body = ""
                for (hop in 0 until 8) {
                    val c = (URL(u).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 8000; readTimeout = 8000
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/140 Mobile Safari/537.36")
                    }
                    val code = c.responseCode
                    val loc = c.getHeaderField("Location")
                    if (code in 300..399 && loc != null) { u = URL(URL(u), loc).toString(); c.disconnect(); continue }
                    if (code == 200) body = c.inputStream.use { s -> val b = ByteArray(200_000); val n = s.read(b).coerceAtLeast(0); String(b, 0, n) }
                    c.disconnect()
                    break
                }
                emit("__nb", id, "done", u + "\n" + body.take(200_000))
            } catch (e: Exception) { emit("__nb", id, "error", e.message ?: "net") }
        }
    }

    @JavascriptInterface
    fun navigate(lat: String, lng: String, address: String, label: String) {
        val uri = if (lat.isNotBlank() && lng.isNotBlank())
            Uri.parse("geo:$lat,$lng?q=$lat,$lng(" + Uri.encode(label) + ")")
        else
            Uri.parse("geo:0,0?q=" + Uri.encode(address))
        val chooser = Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), "Navigatorni tanlang")
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(act, MainActivity::class.java)))
        act.runOnUiThread {
            try { act.startActivity(chooser) } catch (_: Exception) {}
        }
    }

    // ---------------- Fayllar ----------------

    /** Download/DalaDaftari papkasiga saqlaydi. Natija: yo'l yoki "ERR:..." */
    @JavascriptInterface
    fun saveFile(name: String, mime: String, content: String): String = try {
        val v = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DalaDaftari")
        }
        val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
            ?: throw IllegalStateException("insert")
        act.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
        "Download/DalaDaftari/$name"
    } catch (e: Exception) {
        "ERR:" + (e.message ?: "")
    }

    /** Ovoz yozilayotganda ekran o'chib qolmasligi uchun. */
    @JavascriptInterface
    fun keepScreen(on: Boolean) {
        act.runOnUiThread {
            if (on) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @JavascriptInterface
    fun copyText(text: String) {
        act.runOnUiThread {
            val cm = act.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Dala daftari", text))
        }
    }

    fun release() {
        jobs.values.forEach { it.cancel() }
        dCancel = true; dRun = false
        speech?.destroy()
        speech = null
    }
}

/** PCM 16-bit mono → AAC (.m4a). */
private class AacEnc(out: File, private val rate: Int) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var started = false
    private var pts = 0L
    private var done = false

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 48000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    fun feed(b: ByteArray, n: Int) {
        var off = 0
        var guard = 0
        while (off < n && guard++ < 200) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i < 0) { drain(false); continue }
            val ib = codec.getInputBuffer(i) ?: continue
            ib.clear()
            val len = minOf(ib.remaining(), n - off)
            ib.put(b, off, len)
            codec.queueInputBuffer(i, 0, len, pts, 0)
            pts += len / 2 * 1_000_000L / rate
            off += len
            drain(false)
        }
    }

    private fun drain(end: Boolean) {
        var guard = 0
        while (guard++ < 500) {
            val o = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { if (!started) { track = mux.addTrack(codec.outputFormat); mux.start(); started = true } }
                o >= 0 -> {
                    val ob = codec.getOutputBuffer(o)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (ob != null && info.size > 0 && started) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        mux.writeSampleData(track, ob, info)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
            }
        }
    }

    fun finish() {
        if (done) return
        done = true
        try {
            var guard = 0
            while (guard++ < 100) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) { codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); break }
                drain(false)
            }
            drain(true)
        } catch (_: Exception) {}
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { if (started) mux.stop() } catch (_: Exception) {}
        try { mux.release() } catch (_: Exception) {}
    }
}

/** Geozonalar: obyekt atrofida aylana; ichiga kirilganda GeoReceiver bildirishnoma chiqaradi. */
object GeoFence {
    const val PREF = "geo"
    private const val CH = "yaqin"

    fun save(ctx: Context, json: String) { ctx.getSharedPreferences(PREF, 0).edit().putString("cfg", json).apply() }

    fun cfg(ctx: Context): JSONObject? = try { JSONObject(ctx.getSharedPreferences(PREF, 0).getString("cfg", null) ?: return null) } catch (_: Exception) { null }

    private fun pi(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 7, Intent(ctx, GeoReceiver::class.java).setAction("uz.daladaftari.GEOFENCE"),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )

    private fun has(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun register(ctx: Context): String {
        val client = LocationServices.getGeofencingClient(ctx)
        val c = cfg(ctx)
        val items = c?.optJSONArray("items")
        val r = (c?.optDouble("r", 300.0) ?: 300.0).toFloat().coerceIn(100f, 2000f)
        val list = ArrayList<Geofence>()
        if (items != null) for (i in 0 until minOf(items.length(), 95)) {
            try {
                val o = items.getJSONObject(i)
                list += Geofence.Builder()
                    .setRequestId(o.getString("id"))
                    .setCircularRegion(o.getDouble("lat"), o.getDouble("lng"), r)
                    .setExpirationDuration(Geofence.NEVER_EXPIRE)
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
                    .setNotificationResponsiveness(60_000)
                    .build()
            } catch (_: Exception) {}
        }
        val status = when {
            c == null || !c.optBoolean("on") -> "off"
            !has(ctx, Manifest.permission.ACCESS_FINE_LOCATION) || !has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) -> "perm"
            list.isEmpty() -> "empty"
            else -> "ok"
        }
        try {
            client.removeGeofences(pi(ctx)).addOnCompleteListener {
                if (status == "ok") try {
                    client.addGeofences(GeofencingRequest.Builder().setInitialTrigger(0).addGeofences(list).build(), pi(ctx))
                } catch (_: Exception) {}
            }
        } catch (_: Exception) { return "error" }
        return if (status == "ok") "ok:" + list.size else status
    }

    fun notify(ctx: Context, o: JSONObject) {
        if (!has(ctx, Manifest.permission.POST_NOTIFICATIONS)) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH, "Obyekt yaqinida eslatma", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Saqlangan obyektga yaqinlashganda eslatmalar"
        })
        val id = o.optString("id")
        val title = o.optString("title").ifBlank { "Obyekt" }
        val nid = id.hashCode()
        val open = PendingIntent.getActivity(
            ctx, nid, Intent(ctx, MainActivity::class.java).putExtra("openRec", id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val lat = o.optDouble("lat"); val lng = o.optDouble("lng")
        val nav = PendingIntent.getActivity(
            ctx, nid + 1, Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lng?q=$lat,$lng(" + Uri.encode(title) + ")")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = o.optString("text").ifBlank { "Obyekt ma'lumotlarini ko'rib chiqing." }
        val icon = Icon.createWithResource(ctx, R.drawable.ic_launcher_monochrome)
        val n = Notification.Builder(ctx, CH)
            .setSmallIcon(icon)
            .setContentTitle("📍 Yaqindasiz: $title")
            .setContentText(text.lineSequence().firstOrNull() ?: text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(icon, "Yo'l ko'rsatish", nav).build())
            .addAction(Notification.Action.Builder(icon, "Ochish", open).build())
            .build()
        try { nm.notify(nid, n) } catch (_: SecurityException) {}
    }
}

/** Geozonaga kirish hodisasi → bildirishnoma (bir obyekt uchun 4 soatda ko'pi bilan bir marta). */
class GeoReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val ev = GeofencingEvent.fromIntent(intent) ?: return
        if (ev.hasError() || ev.geofenceTransition != Geofence.GEOFENCE_TRANSITION_ENTER) return
        val cfg = GeoFence.cfg(ctx) ?: return
        if (!cfg.optBoolean("on")) return
        val items = cfg.optJSONArray("items") ?: return
        val prefs = ctx.getSharedPreferences(GeoFence.PREF, 0)
        val now = System.currentTimeMillis()
        ev.triggeringGeofences?.forEach { g ->
            val id = g.requestId
            var o: JSONObject? = null
            for (i in 0 until items.length()) { val x = items.optJSONObject(i); if (x?.optString("id") == id) { o = x; break } }
            val item = o ?: return@forEach
            if (now - prefs.getLong("t_$id", 0L) < 4 * 3_600_000L) return@forEach
            prefs.edit().putLong("t_$id", now).apply()
            GeoFence.notify(ctx, item)
        }
    }
}

/** Telefon qayta yoqilganda yoki ilova yangilanganda geozonalarni tiklash. */
class GeoBoot : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            try { GeoFence.register(ctx) } catch (_: Exception) {}
            runCatching { OfficeWifi.restore(ctx, intent.action == Intent.ACTION_BOOT_COMPLETED) }
            try { Meet.schedule(ctx) } catch (_: Exception) {}
        }
    }
}
