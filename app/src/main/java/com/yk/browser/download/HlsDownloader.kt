package com.yk.browser.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HLS (m3u8) downloader: master/media playlist parsing, AES-128 decrypt,
 * EXT-X-MAP (fMP4) + EXT-X-BYTERANGE, parallel segment fetch (max 8,
 * respects the "connection count" setting), ordered join, pause/resume
 * via nextIndex persisted in DownloadEntity.extra.
 * Live streams and DRM (SAMPLE-AES / non-identity KEYFORMAT) are refused
 * with an honest Bengali message. Runs inside DownloadEngine's job so
 * pause/resume/cancel/service/notifications are shared with file downloads.
 * No Transformer remux: TS stays .ts, fMP4 stays .mp4.
 */
object HlsDownloader {

    data class Variant(
        val bandwidth: Long,
        val width: Int,
        val height: Int,
        val url: String
    )

    data class InspectResult(
        val isMaster: Boolean,
        val variants: List<Variant>,
        val durationSec: Double,
        val isLive: Boolean
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private data class Seg(
        val uri: String,
        val duration: Double,
        val byteRange: Pair<Long, Long?>?,
        val keyUri: String?,
        val keyIv: ByteArray?,
        val keyMethod: String?,
        val mapUri: String?
    )

    private data class Playlist(
        val isMaster: Boolean,
        val variants: List<Variant>,
        val segments: List<Seg>,
        val isLive: Boolean,
        val durationSec: Double,
        val isFmp4: Boolean
    )

    // ---- entry points (called from MainActivity / DownloadEngine) ----

    /** Insert an HLS row and start it through the engine (service + job). */
    fun start(
        context: Context,
        url: String,
        fileName: String,
        mimeType: String,
        referer: String?,
        userAgent: String?,
        cookie: String?,
        incognito: Boolean,
        variantUrl: String?
    ) {
        val extra = JSONObject().apply {
            if (variantUrl != null) put("variantUrl", variantUrl)
            put("nextIndex", 0)
            put("totalSegments", 0)
        }.toString()
        DownloadEngine.startHls(
            context, url, fileName, mimeType, referer, userAgent, cookie, incognito, extra
        )
    }

    /** Peek at a playlist without downloading: master? variants? duration? live? */
    suspend fun inspect(
        url: String, referer: String?, userAgent: String?, cookie: String?, incognito: Boolean
    ): InspectResult = withContext(Dispatchers.IO) {
        val text = fetchText(url, referer, userAgent, cookie, incognito)
        val pl = parsePlaylist(url, text)
        if (!pl.isMaster) {
            return@withContext InspectResult(false, emptyList(), pl.durationSec, pl.isLive)
        }
        var durationSec = 0.0
        var isLive = false
        if (pl.variants.isNotEmpty()) {
            try {
                val mediaText = fetchText(pl.variants[0].url, referer, userAgent, cookie, incognito)
                val media = parsePlaylist(pl.variants[0].url, mediaText)
                durationSec = media.durationSec
                isLive = media.isLive
            } catch (e: Exception) { /* size stays unknown */ }
        }
        InspectResult(true, pl.variants, durationSec, isLive)
    }

    /** One HLS download. Called from DownloadEngine.runDownloadOnce (HLS rows only).
     *  CancellationException propagates so the engine can mark it PAUSED. */
    suspend fun run(app: Context, id: Long) {
        val dao = DownloadDatabase.get(app).downloadDao()
        var entity = dao.getById(id) ?: return
        if (entity.status == DownloadStatus.COMPLETED) return
        val extraJson = try { JSONObject(entity.extra ?: "{}") } catch (e: Exception) { JSONObject() }
        val variantUrl = extraJson.optString("variantUrl", null as String?)
        var nextIndex = extraJson.optInt("nextIndex", 0)
        val incognito = entity.incognito

        val headers = { u: String -> buildHeaders(u, entity.referer, entity.userAgent, entity.cookie, incognito) }
        val masterText = fetchText(entity.url, entity.referer, entity.userAgent, entity.cookie, incognito)
        var playlist = parsePlaylist(entity.url, masterText)
        var chosenVariant: Variant? = null
        if (playlist.isMaster) {
            chosenVariant = playlist.variants.firstOrNull { it.url == variantUrl }
                ?: playlist.variants.maxByOrNull { it.bandwidth }
                ?: throw IOException("মাস্টার প্লেলিস্টে কোনো ভিডিও নেই")
            val mediaText = fetchText(chosenVariant.url, entity.referer, entity.userAgent, entity.cookie, incognito)
            playlist = parsePlaylist(chosenVariant.url, mediaText)
        }
        if (playlist.isLive) throw IOException("লাইভ স্ট্রিম ডাউনলোড হয় না")
        if (playlist.segments.isEmpty()) throw IOException("প্লেলিস্টে কোনো সেগমেন্ট নেই")

        // Estimated total size (bandwidth x duration / 8); "~" in the list UI.
        val estTotal = if (chosenVariant != null && playlist.durationSec > 0) {
            (chosenVariant.bandwidth * playlist.durationSec / 8).toLong()
        } else -1L
        val isFmp4 = playlist.isFmp4
        var fileName = entity.fileName
        val wantExt = if (isFmp4) ".mp4" else ".ts"
        if (!fileName.lowercase().endsWith(wantExt)) {
            fileName = fileName.substringBeforeLast('.', fileName) + wantExt
        }
        val mime = if (isFmp4) "video/mp4" else "video/mp2t"

        val fresh = entity.fileUri == null && entity.filePath == null
        val destIsNew = fresh || nextIndex == 0
        val dest: Dest
        if (destIsNew) {
            // Fresh start (or a restart from scratch): drop any old partial file, new destination.
            if (!fresh) {
                try {
                    if (entity.fileUri != null) app.contentResolver.delete(Uri.parse(entity.fileUri), null, null)
                    else if (entity.filePath != null) File(entity.filePath).delete()
                } catch (e: Exception) { /* skip */ }
            }
            dest = createDestination(app, uniqueFileName(app, fileName), mime)
            dao.update(
                entity.copy(
                    fileName = dest.name, mimeType = mime,
                    totalBytes = if (estTotal > 0) estTotal else entity.totalBytes,
                    downloadedBytes = 0, fileUri = dest.uri?.toString(),
                    filePath = dest.file?.absolutePath
                )
            )
            nextIndex = 0
            persistExtra(dao, id, variantUrl, playlist.segments.size, 0)
        } else {
            dest = openDestination(app, entity)
            dao.update(entity.copy(totalBytes = if (estTotal > 0) estTotal else entity.totalBytes))
        }
        entity = dao.getById(id) ?: return
        dao.setStatus(id, DownloadStatus.RUNNING)
        entity = dao.getById(id) ?: return
        DownloadNotifier.updateProgress(app, entity, null)

        val tmpDir = File(app.cacheDir, "hls_$id").apply { mkdirs() }
        val keyCache = mutableMapOf<String, ByteArray>()
        val maxParallel = DownloadPrefs.getMaxConnections(app).coerceIn(1, 8)
        var writtenBytes = entity.downloadedBytes
        var lastPersistMs = 0L
        val startMs = System.currentTimeMillis()
        try {
            coroutineScope {
                val sem = Semaphore(maxParallel)
                // Fetch segments nextIndex..end in parallel into temp files.
                val jobs = (nextIndex until playlist.segments.size).map { idx ->
                    async(Dispatchers.IO) {
                        var attempt = 0
                        while (true) {
                            try {
                                sem.withPermit {
                                    val bytes = fetchSegment(
                                        playlist.segments[idx], headers, keyCache
                                    )
                                    File(tmpDir, "seg_$idx.bin").writeBytes(bytes)
                                }
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                attempt++
                                if (attempt >= 3) throw IOException(
                                    "সেগমেন্ট ${idx + 1} নামানো যায়নি: ${e.message}"
                                )
                                delay(1000L * attempt)
                            }
                        }
                    }
                }
                // Ordered writer: appends temp files strictly in order.
                var idx = nextIndex
                while (idx < playlist.segments.size) {
                    val f = File(tmpDir, "seg_$idx.bin")
                    var waited = 0
                    while (!f.exists()) {
                        jobs.forEach { if (it.isCompleted && it.isCancelled) throw CancellationException("paused") }
                        if (jobs.all { it.isCompleted }) {
                            // A fetch job failed: surface its error.
                            jobs.awaitAll()
                            throw IOException("সেগমেন্ট ${idx + 1} পাওয়া যায়নি")
                        }
                        delay(100)
                        waited += 100
                        if (waited > 120_000) throw IOException("সেগমেন্ট ${idx + 1} সময়মতো আসেনি")
                    }
                    val bytes = f.readBytes()
                    // fMP4: the init segment (EXT-X-MAP) goes first, once —
                    // on a fresh file, or a from-scratch restart (old file deleted).
                    if (idx == nextIndex && isFmp4) {
                        val mapUri = playlist.segments.firstOrNull()?.mapUri
                        if (mapUri != null && destIsNew) {
                            val init = fetchBytes(mapUri, headers)
                            dest.channel.write(ByteBuffer.wrap(init))
                            writtenBytes += init.size
                        }
                    }
                    dest.channel.write(ByteBuffer.wrap(bytes))
                    writtenBytes += bytes.size
                    f.delete()
                    idx++
                    val now = System.currentTimeMillis()
                    if (now - lastPersistMs > 1000) {
                        lastPersistMs = now
                        dao.update(entity.copy(downloadedBytes = writtenBytes))
                        dao.setExtra(id, extraJson(JSONObject().apply {
                            if (variantUrl != null) put("variantUrl", variantUrl)
                            put("nextIndex", idx)
                            put("totalSegments", playlist.segments.size)
                        }))
                        val elapsed = ((now - startMs) / 1000).coerceAtLeast(1)
                        val speed = writtenBytes / elapsed
                        val eta = if (speed > 0 && entity.totalBytes > 0) {
                            (entity.totalBytes - writtenBytes) / speed
                        } else -1L
                        DownloadNotifier.updateProgress(
                            app, entity.copy(downloadedBytes = writtenBytes),
                            LiveStats(speed, eta, writtenBytes)
                        )
                    }
                }
                jobs.awaitAll()
            }
            // ---- finalize ----
            dest.close()
            entity = dao.getById(id) ?: return
            if (entity.fileUri != null) {
                val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                try { app.contentResolver.update(Uri.parse(entity.fileUri), values, null, null) } catch (e: Exception) { /* skip */ }
            }
            dao.update(entity.copy(downloadedBytes = writtenBytes, totalBytes = writtenBytes))
            dao.setStatus(id, DownloadStatus.COMPLETED)
            entity = dao.getById(id) ?: return
            DownloadNotifier.showCompleted(app, entity)
        } finally {
            try { dest.close() } catch (e: Exception) { /* skip */ }
            // Temp segment files are re-fetched on resume (from nextIndex).
            try { tmpDir.deleteRecursively() } catch (e: Exception) { /* skip */ }
        }
    }

    // ---- playlist parsing ----

    private fun parsePlaylist(baseUrl: String, text: String): Playlist {
        val lines = text.lines()
        var isMaster = false
        val variants = mutableListOf<Variant>()
        val segments = mutableListOf<Seg>()
        var isLive = true
        var mediaSequence = 0
        var durationSec = 0.0
        var isFmp4 = false
        var curKeyUri: String? = null
        var curKeyIv: ByteArray? = null
        var curKeyMethod: String? = null
        var curMapUri: String? = null
        var pendingDuration = 0.0
        var pendingByteRange: Pair<Long, Long?>? = null
        var prevByteRangeEnd = 0L
        var segIndex = 0
        var i = 0
        while (i < lines.size) {
            val raw = lines[i].trim()
            i++
            when {
                raw.startsWith("#EXT-X-STREAM-INF:") -> {
                    isMaster = true
                    val attrs = parseAttrs(raw.substringAfter(':'))
                    val bw = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                    val res = attrs["RESOLUTION"] ?: ""
                    val w = res.substringBefore('x').toIntOrNull() ?: 0
                    val h = res.substringAfter('x', "").toIntOrNull() ?: 0
                    // The variant URL is the next non-empty, non-# line.
                    while (i < lines.size && (lines[i].isBlank() || lines[i].startsWith("#"))) i++
                    if (i < lines.size) {
                        variants.add(Variant(bw, w, h, resolveUrl(baseUrl, lines[i].trim())))
                        i++
                    }
                }
                raw.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = raw.substringAfter(':').trim().toIntOrNull() ?: 0
                }
                raw == "#EXT-X-ENDLIST" -> isLive = false
                raw.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttrs(raw.substringAfter(':'))
                    val method = attrs["METHOD"] ?: "NONE"
                    val format = attrs["KEYFORMAT"] ?: "identity"
                    if (method == "SAMPLE-AES" || (method != "NONE" && method != "AES-128")) {
                        throw IOException("সুরক্ষিত স্ট্রিম, ডাউনলোড সম্ভব নয়")
                    }
                    if (method != "NONE" && format != "identity") {
                        throw IOException("সুরক্ষিত স্ট্রিম, ডাউনলোড সম্ভব নয়")
                    }
                    curKeyMethod = if (method == "NONE") null else method
                    curKeyUri = attrs["URI"]?.trim('"')?.let { resolveUrl(baseUrl, it) }
                    curKeyIv = attrs["IV"]?.let { hexToBytes(it.removePrefix("0x")) }
                }
                raw.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttrs(raw.substringAfter(':'))
                    curMapUri = attrs["URI"]?.trim('"')?.let { resolveUrl(baseUrl, it) }
                    isFmp4 = true
                }
                raw.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = raw.substringAfter(':').trim()
                    val len = spec.substringBefore('@').toLongOrNull() ?: 0L
                    val off = spec.substringAfter('@', "").toLongOrNull() ?: prevByteRangeEnd
                    pendingByteRange = len to off
                    prevByteRangeEnd = off + len
                }
                raw.startsWith("#EXTINF:") -> {
                    pendingDuration = raw.substringAfter(':').substringBefore(',').trim()
                        .toDoubleOrNull() ?: 0.0
                    durationSec += pendingDuration
                }
                raw.isNotEmpty() && !raw.startsWith("#") -> {
                    val uri = resolveUrl(baseUrl, raw)
                    val iv = curKeyIv ?: run {
                        // Default IV: media sequence number as 16-byte big-endian.
                        val seq = (mediaSequence + segIndex).toLong()
                        ByteArray(16).also { b ->
                            for (k in 0 until 8) b[15 - k] = ((seq shr (k * 8)) and 0xFF).toByte()
                        }
                    }
                    segments.add(
                        Seg(uri, pendingDuration, pendingByteRange, curKeyUri, iv, curKeyMethod, curMapUri)
                    )
                    segIndex++
                    pendingDuration = 0.0
                    pendingByteRange = null
                }
            }
        }
        return Playlist(isMaster, variants, segments, isLive, durationSec, isFmp4)
    }

    private fun parseAttrs(s: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val re = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")
        re.findAll(s).forEach { m ->
            out[m.groupValues[1]] = m.groupValues[2].trim('"')
        }
        return out
    }

    private fun resolveUrl(base: String, rel: String): String = try {
        URL(URL(base), rel).toString()
    } catch (e: Exception) {
        rel
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    // ---- fetching ----

    private fun buildHeaders(
        url: String, referer: String?, userAgent: String?, cookie: String?, incognito: Boolean
    ): Map<String, String> {
        val h = HashMap<String, String>()
        userAgent?.let { h["User-Agent"] = it }
        if (!incognito) {
            val c = try { CookieManager.getInstance().getCookie(url) } catch (e: Exception) { null }
                ?: cookie
            if (!c.isNullOrEmpty()) h["Cookie"] = c
        }
        referer?.let { h["Referer"] = it }
        try {
            val u = Uri.parse(referer ?: url)
            if (u.scheme != null && u.host != null) h["Origin"] = "${u.scheme}://${u.host}"
        } catch (e: Exception) { /* skip */ }
        h["Accept"] = "*/*"
        return h
    }

    private suspend fun fetchText(
        url: String, referer: String?, userAgent: String?, cookie: String?, incognito: Boolean
    ): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).apply {
            buildHeaders(url, referer, userAgent, cookie, incognito).forEach { (k, v) -> header(k, v) }
        }.get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("প্লেলিস্ট পাওয়া যায়নি (HTTP ${resp.code})")
            resp.body?.string() ?: throw IOException("খালি প্লেলিস্ট")
        }
    }

    private suspend fun fetchBytes(url: String, headers: (String) -> Map<String, String>): ByteArray =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).apply {
                headers(url).forEach { (k, v) -> header(k, v) }
            }.get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                resp.body?.bytes() ?: ByteArray(0)
            }
        }

    private suspend fun fetchSegment(
        seg: Seg, headers: (String) -> Map<String, String>, keyCache: MutableMap<String, ByteArray>
    ): ByteArray {
        val req = Request.Builder().url(seg.uri).apply {
            headers(seg.uri).forEach { (k, v) -> header(k, v) }
            seg.byteRange?.let { (len, off) ->
                val start = off ?: 0L
                header("Range", "bytes=$start-${start + len - 1}")
            }
        }.get().build()
        val raw = withContext(Dispatchers.IO) {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                resp.body?.bytes() ?: ByteArray(0)
            }
        }
        if (seg.keyMethod == "AES-128" && seg.keyUri != null) {
            val key = keyCache.getOrPut(seg.keyUri) { fetchBytes(seg.keyUri, headers) }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(seg.keyIv ?: ByteArray(16))
            )
            return cipher.doFinal(raw)
        }
        return raw
    }

    // ---- destination file (mirrors DownloadEngine's MediaStore/direct logic) ----

    private class Dest(val channel: FileChannel, val uri: Uri?, val file: File?, val pfd: android.os.ParcelFileDescriptor?, val name: String) {
        fun close() {
            try { channel.close() } catch (e: Exception) { /* skip */ }
            try { pfd?.close() } catch (e: Exception) { /* skip */ }
        }
    }

    private fun createDestination(context: Context, fileName: String, mimeType: String): Dest {
        return if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: throw IOException("MediaStore insert failed")
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Cannot open download file")
            val channel = FileOutputStream(pfd.fileDescriptor).channel
            Dest(channel, uri, null, pfd, fileName)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            val raf = RandomAccessFile(file, "rw")
            Dest(raf.channel, null, file, null, fileName)
        }
    }

    private fun openDestination(context: Context, entity: DownloadEntity): Dest {
        return if (entity.fileUri != null) {
            val uri = Uri.parse(entity.fileUri)
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Cannot reopen download file")
            val channel = FileOutputStream(pfd.fileDescriptor).channel
            // Resume appends after what was already written.
            channel.position(entity.downloadedBytes)
            Dest(channel, uri, null, pfd, entity.fileName)
        } else {
            val file = File(entity.filePath ?: throw IOException("No file path"))
            val raf = RandomAccessFile(file, "rw")
            // Resume appends at the end of what was already written.
            raf.seek(entity.downloadedBytes)
            Dest(raf.channel, null, file, null, entity.fileName)
        }
    }

    private fun mediaStoreNameExists(context: Context, name: String): Boolean {
        return try {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(name), null
            )?.use { it.count > 0 } ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun uniqueFileName(context: Context, name: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            if (!mediaStoreNameExists(context, name)) return name
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            for (i in 1..Int.MAX_VALUE) {
                val candidate = "$base ($i)$ext"
                if (!mediaStoreNameExists(context, candidate)) return candidate
            }
            return name
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!File(dir, name).exists()) return name
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 1
            while (File(dir, "$base ($i)$ext").exists()) i++
            return "$base ($i)$ext"
        }
    }

    private suspend fun persistExtra(
        dao: DownloadDao, id: Long, variantUrl: String?, totalSegments: Int, nextIndex: Int
    ) {
        val json = JSONObject().apply {
            if (variantUrl != null) put("variantUrl", variantUrl)
            put("nextIndex", nextIndex)
            put("totalSegments", totalSegments)
        }.toString()
        dao.setExtra(id, json)
    }

    private fun extraJson(obj: JSONObject): String = obj.toString()
}
