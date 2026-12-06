package com.yk.browser.download

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.URLUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

/** In-memory live stats (never in the database): rolling speed + ETA. */
data class LiveStats(
    val speedBytesPerSec: Long,
    val etaSeconds: Long,
    val downloadedBytes: Long
)

private class FileChangedException : IOException("File changed on server")

/** Multi-connection download engine (OkHttp + Range), UC-style: parallel segments,
 *  work stealing, pause/resume across app restarts, auto pause/resume on network loss. */
object DownloadEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private const val BUFFER_SIZE = 256 * 1024
    private const val PERSIST_INTERVAL_MS = 1000L
    private const val PERSIST_MIN_BYTES = 1024 * 1024L
    private const val SPEED_WINDOW_MS = 3000L
    private const val STEAL_MIN_REMAINING = 512 * 1024L

    private val activeJobs = mutableMapOf<Long, Job>()
    private val liveStats = mutableMapOf<Long, LiveStats>()
    private val pauseReasons = mutableMapOf<Long, String>()
    private val initDone = AtomicBoolean(false)
    private val networkWasLost = AtomicBoolean(false)
    private lateinit var appContext: Context

    // ---- public API ----

    /** One-time per process: stale RUNNING rows become PAUSED; network watcher starts. */
    fun ensureInit(context: Context) {
        if (!initDone.compareAndSet(false, true)) return
        appContext = context.applicationContext
        registerNetworkCallback()
        scope.launch {
            val dao = DownloadDatabase.get(appContext).downloadDao()
            dao.getActive().forEach { dao.setStatus(it.id, DownloadStatus.PAUSED) }
        }
    }

    /** Starts a new download (called from MainActivity.startDownload). */
    fun start(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        referer: String?,
        incognito: Boolean,
        cookie: String?,
        fileName: String? = null
    ) {
        ensureInit(context)
        val app = context.applicationContext
        scope.launch {
            val dao = DownloadDatabase.get(app).downloadDao()
            val id = dao.insert(
                DownloadEntity(
                    url = url,
                    fileName = fileName
                        ?: URLUtil.guessFileName(url, contentDisposition, mimeType),
                    mimeType = mimeType ?: "application/octet-stream",
                    incognito = incognito,
                    referer = referer,
                    userAgent = userAgent,
                    cookie = cookie
                )
            )
            startServiceFor(app, id)
            launchDownload(app, id)
        }
    }

    /** Starts an HLS download (player download button / found-videos sheet). */
    fun startHls(
        context: Context,
        url: String,
        fileName: String,
        mimeType: String,
        referer: String?,
        userAgent: String?,
        cookie: String?,
        incognito: Boolean,
        extra: String
    ) {
        ensureInit(context)
        val app = context.applicationContext
        scope.launch {
            val dao = DownloadDatabase.get(app).downloadDao()
            val id = dao.insert(
                DownloadEntity(
                    url = url,
                    fileName = fileName,
                    mimeType = mimeType,
                    incognito = incognito,
                    referer = referer,
                    userAgent = userAgent,
                    cookie = cookie,
                    kind = "HLS",
                    extra = extra
                )
            )
            startServiceFor(app, id)
            launchDownload(app, id)
        }
    }

    fun pause(context: Context, id: Long) {
        scope.launch {
            val job = synchronized(activeJobs) { activeJobs.remove(id) }
            job?.cancelAndJoin()
            val e = DownloadDatabase.get(context).downloadDao().getById(id)
            if (e != null && e.status == DownloadStatus.PAUSED) {
                DownloadNotifier.showPaused(context, e)
            }
        }
    }

    fun resume(context: Context, id: Long) {
        ensureInit(context)
        val app = context.applicationContext
        scope.launch {
            val dao = DownloadDatabase.get(app).downloadDao()
            val e = dao.getById(id) ?: return@launch
            if (e.status == DownloadStatus.COMPLETED) return@launch
            if (synchronized(activeJobs) { activeJobs.containsKey(id) }) return@launch
            dao.setStatus(id, DownloadStatus.QUEUED)
            startServiceFor(app, id)
            launchDownload(app, id)
        }
    }

    fun retry(context: Context, id: Long) = resume(context, id)

    fun cancel(context: Context, id: Long) {
        scope.launch {
            val job = synchronized(activeJobs) { activeJobs.remove(id) }
            job?.cancelAndJoin()
            val dao = DownloadDatabase.get(context).downloadDao()
            val e = dao.getById(id)
            if (e != null) {
                deleteDestination(context, e)
                dao.deleteSegments(id)
                dao.deleteById(id)
            }
            DownloadNotifier.cancel(context, id)
        }
    }

    fun delete(context: Context, id: Long, deleteFile: Boolean) {
        scope.launch {
            val job = synchronized(activeJobs) { activeJobs.remove(id) }
            job?.cancelAndJoin()
            val dao = DownloadDatabase.get(context).downloadDao()
            val e = dao.getById(id)
            if (e != null) {
                if (deleteFile) deleteDestination(context, e)
                dao.deleteSegments(id)
                dao.deleteById(id)
            }
            DownloadNotifier.cancel(context, id)
        }
    }

    fun deleteAll(context: Context) {
        scope.launch {
            // Stop running downloads first.
            val jobs = synchronized(activeJobs) {
                val js = activeJobs.values.toList()
                activeJobs.clear()
                js
            }
            jobs.forEach { it.cancelAndJoin() }
            val dao = DownloadDatabase.get(context).downloadDao()
            val rows = dao.getAllOnce()
            for (e in rows) deleteDestination(context, e)
            dao.deleteAll()
            DownloadNotifier.cancelAll(context)
        }
    }

    fun getLive(id: Long): LiveStats? = synchronized(liveStats) { liveStats[id] }

    fun hasActive(): Boolean = synchronized(activeJobs) { activeJobs.isNotEmpty() }

    fun isRunning(id: Long): Boolean = synchronized(activeJobs) { activeJobs.containsKey(id) }

    // ---- internals ----

    private fun startServiceFor(context: Context, id: Long) {
        val intent = Intent(context, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START
            putExtra(DownloadService.EXTRA_DOWNLOAD_ID, id)
        }
        try {
            context.startForegroundService(intent)
        } catch (e: Exception) {
            // Foreground service could not start (rare); the download still runs.
        }
    }

    private fun launchDownload(context: Context, id: Long) {
        synchronized(activeJobs) {
            if (activeJobs.containsKey(id)) return
            val job = scope.launch { runDownload(context, id) }
            activeJobs[id] = job
        }
    }

    private fun registerNetworkCallback() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                networkWasLost.set(true)
                scope.launch { pauseAllForNetworkLoss() }
            }

            override fun onAvailable(network: Network) {
                if (networkWasLost.compareAndSet(true, false)) {
                    scope.launch { resumeNoNetworkPaused() }
                }
            }
        })
    }

    private suspend fun pauseAllForNetworkLoss() {
        val ids = synchronized(activeJobs) { activeJobs.keys.toList() }
        for (id in ids) {
            pauseReasons[id] = DownloadStatus.PAUSED_NO_NETWORK
            val job = synchronized(activeJobs) { activeJobs.remove(id) }
            job?.cancelAndJoin()
        }
    }

    private suspend fun resumeNoNetworkPaused() {
        val dao = DownloadDatabase.get(appContext).downloadDao()
        for (e in dao.getByStatus(DownloadStatus.PAUSED_NO_NETWORK)) {
            resume(appContext, e.id)
        }
    }

    // ---- one download ----

    private data class ProbeResult(
        val rangeSupported: Boolean,
        val total: Long,
        val contentDisposition: String?,
        val etag: String?,
        val lastModified: String?
    )

    private class Destination(
        val channel: FileChannel,
        val uri: Uri?,
        val file: File?,
        private val pfd: ParcelFileDescriptor?
    ) {
        private val writeLock = Any()

        fun write(bytes: ByteArray, len: Int, pos: Long) {
            synchronized(writeLock) {
                channel.write(ByteBuffer.wrap(bytes, 0, len), pos)
            }
        }

        fun close() {
            try { channel.close() } catch (e: Exception) { /* skip */ }
            try { pfd?.close() } catch (e: Exception) { /* skip */ }
        }
    }

    private class SegState(
        val dbId: Long,
        val start: Long,
        @Volatile var end: Long,
        @Volatile var downloaded: Long,
        @Volatile var claimed: Boolean = false
    ) {
        val remaining: Long get() = (end - start + 1 - downloaded).coerceAtLeast(0)
        var lastPersistMs: Long = 0
        var lastPersistedBytes: Long = 0
    }

    private class SpeedTracker {
        private val samples = ArrayDeque<Pair<Long, Long>>()
        @Synchronized
        fun add(nowMs: Long, totalBytes: Long) {
            samples.addLast(nowMs to totalBytes)
            while (samples.isNotEmpty() && nowMs - samples.first().first > SPEED_WINDOW_MS) {
                samples.removeFirst()
            }
        }

        @Synchronized
        fun speedBytesPerSec(): Long {
            if (samples.size < 2) return 0
            val first = samples.first()
            val last = samples.last()
            val dtMs = last.first - first.first
            if (dtMs <= 0) return 0
            return (last.second - first.second) * 1000 / dtMs
        }
    }

    /** One download, with a single from-scratch restart if the server file changed. */
    private suspend fun runDownload(context: Context, id: Long) {
        var restarted = false
        try {
            while (true) {
                try {
                    runDownloadOnce(context, id)
                    return
                } catch (e: FileChangedException) {
                    if (restarted) throw IOException("File changed on server")
                    restarted = true
                    withContext(NonCancellable) {
                        val dao = DownloadDatabase.get(context).downloadDao()
                        val current = dao.getById(id)
                        if (current != null) {
                            deleteDestination(context, current)
                            dao.deleteSegments(id)
                            dao.update(
                                current.copy(
                                    fileUri = null, filePath = null,
                                    downloadedBytes = 0, totalBytes = -1,
                                    etag = null, lastModified = null
                                )
                            )
                        }
                    }
                }
            }
        } finally {
            synchronized(activeJobs) { activeJobs.remove(id) }
            synchronized(liveStats) { liveStats.remove(id) }
        }
    }

    private suspend fun runDownloadOnce(context: Context, id: Long) {
        val app = context.applicationContext
        val dao = DownloadDatabase.get(app).downloadDao()
        var entity = dao.getById(id) ?: return
        if (entity.status == DownloadStatus.COMPLETED) return
        // HLS rows run through HlsDownloader (same job/service/notifications);
        // pause/cancel/failure handling below still applies via the exceptions
        // it throws (CancellationException -> PAUSED, other -> FAILED).
        if (entity.kind == "HLS") {
            HlsDownloader.run(app, id)
            return
        }
        var dest: Destination? = null
        try {
            val headers = buildHeaders(entity)
            val probe = probe(entity.url, headers)

            val canResume = entity.fileUri != null || entity.filePath != null
            val resumeOk = canResume && probe.rangeSupported && probe.total > 0 &&
                probe.total == entity.totalBytes &&
                (entity.etag == null || probe.etag == null || probe.etag == entity.etag)

            val segments: List<SegmentEntity>
            if (!resumeOk) {
                if (canResume) {
                    deleteDestination(app, entity)
                    dao.deleteSegments(id)
                }
                val created = createFresh(app, dao, entity, probe)
                dest = created.first
                segments = created.second
                entity = dao.getById(id) ?: return
            } else {
                dest = openDestination(app, entity)
                val existing = dao.getSegments(id)
                segments = if (existing.isEmpty()) {
                    createSegments(dao, id, entity.totalBytes)
                } else {
                    existing
                }
            }

            dao.setStatus(id, DownloadStatus.RUNNING)
            entity = dao.getById(id) ?: return
            DownloadNotifier.updateProgress(app, entity, null)
            downloadAll(app, dao, entity, dest, segments, headers)

            // ---- finalize ----
            entity = dao.getById(id) ?: return
            val total = entity.totalBytes
            if (total > 0 && entity.downloadedBytes != total) {
                throw IOException("অসম্পূর্ণ ডাউনলোড (${entity.downloadedBytes}/$total)")
            }
            if (total < 0) {
                dao.update(entity.copy(totalBytes = entity.downloadedBytes))
                entity = dao.getById(id) ?: return
            }
            dest.close()
            dest = null
            if (entity.fileUri != null) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                try {
                    app.contentResolver.update(Uri.parse(entity.fileUri), values, null, null)
                } catch (e: Exception) { /* skip */ }
            }
            dao.setStatus(id, DownloadStatus.COMPLETED)
            entity = dao.getById(id) ?: return
            DownloadNotifier.showCompleted(app, entity)
        } catch (e: CancellationException) {
            // Pause (or network loss): persist progress, mark paused.
            withContext(NonCancellable) {
                try { dest?.close() } catch (ex: Exception) { /* skip */ }
                val reason = pauseReasons.remove(id) ?: DownloadStatus.PAUSED
                try {
                    val current = dao.getById(id)
                    if (current != null &&
                        (current.status == DownloadStatus.RUNNING ||
                            current.status == DownloadStatus.QUEUED)
                    ) {
                        dao.setStatus(id, reason)
                    }
                } catch (ex: Exception) { /* skip */ }
            }
            throw e
        } catch (e: FileChangedException) {
            // Server file changed mid-download: the outer loop restarts from scratch.
            try { dest?.close() } catch (ex: Exception) { /* skip */ }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable) {
                try { dest?.close() } catch (ex: Exception) { /* skip */ }
                try {
                    val current = dao.getById(id)
                    if (current != null && current.status != DownloadStatus.COMPLETED) {
                        dao.update(
                            current.copy(
                                status = DownloadStatus.FAILED,
                                errorMessage = e.message?.take(200)
                            )
                        )
                        DownloadNotifier.showFailed(app, current.copy(status = DownloadStatus.FAILED))
                    }
                } catch (ex: Exception) { /* skip */ }
            }
        } finally {
            try { dest?.close() } catch (e: Exception) { /* skip */ }
        }
    }

    private fun buildHeaders(entity: DownloadEntity): Map<String, String> {
        val h = HashMap<String, String>()
        entity.userAgent?.let { h["User-Agent"] = it }
        entity.cookie?.let { h["Cookie"] = it }
        entity.referer?.let { h["Referer"] = it }
        h["Accept-Encoding"] = "identity"
        return h
    }

    private fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder {
        headers.forEach { (k, v) -> header(k, v) }
        return this
    }

    private suspend fun probe(url: String, headers: Map<String, String>): ProbeResult {
        val req = Request.Builder().url(url).header("Range", "bytes=0-0")
            .applyHeaders(headers).get().build()
        val resp = executeCall(req)
        resp.use {
            val total = it.header("Content-Range")
                ?.substringAfter('/', "")
                ?.toLongOrNull()
                ?: it.header("Content-Length")?.toLongOrNull() ?: -1
            return ProbeResult(
                rangeSupported = it.code == 206,
                total = total,
                contentDisposition = it.header("Content-Disposition"),
                etag = it.header("ETag"),
                lastModified = it.header("Last-Modified")
            )
        }
    }

    /** Creates the destination file + segment rows for a fresh download. */
    private suspend fun createFresh(
        context: Context,
        dao: DownloadDao,
        entity: DownloadEntity,
        probe: ProbeResult
    ): Pair<Destination, List<SegmentEntity>> {
        val fileName = uniqueFileName(
            context,
            parseFileName(probe.contentDisposition, entity.url, entity.mimeType)
        )
        val total = probe.total
        if (total > 0) checkFreeSpace(context, total)
        val dest = createDestination(context, fileName, entity.mimeType, total)
        val updated = entity.copy(
            fileName = fileName,
            totalBytes = total,
            downloadedBytes = 0,
            etag = probe.etag,
            lastModified = probe.lastModified,
            fileUri = dest.uri?.toString(),
            filePath = dest.file?.absolutePath
        )
        dao.update(updated)
        val segments = createSegments(dao, updated.id, total)
        return dest to segments
    }

    private suspend fun createSegments(
        dao: DownloadDao,
        downloadId: Long,
        total: Long
    ): List<SegmentEntity> {
        if (total <= 0) {
            // Unknown size: one open-ended segment, sequential download.
            val id = dao.insertSegment(
                SegmentEntity(downloadId = downloadId, start = 0, end = Long.MAX_VALUE)
            )
            return listOf(SegmentEntity(id, downloadId, 0, Long.MAX_VALUE, 0))
        }
        val n = connectionsFor(total, DownloadPrefs.getMaxConnections(appContext))
        val part = total / n
        var start = 0L
        val rows = mutableListOf<SegmentEntity>()
        for (i in 0 until n) {
            val end = if (i == n - 1) total - 1 else start + part - 1
            val rowId = dao.insertSegment(
                SegmentEntity(downloadId = downloadId, start = start, end = end)
            )
            rows.add(SegmentEntity(rowId, downloadId, start, end, 0))
            start = end + 1
        }
        return rows
    }

    /** Connections by file size, capped by the user's setting. */
    private fun connectionsFor(totalBytes: Long, maxPref: Int): Int {
        val bySize = when {
            totalBytes < 2L * 1024 * 1024 -> 1
            totalBytes < 20L * 1024 * 1024 -> 4
            totalBytes < 100L * 1024 * 1024 -> 8
            else -> 16
        }
        return min(bySize, maxPref).coerceAtLeast(1)
    }

    private fun createDestination(
        context: Context,
        fileName: String,
        mimeType: String,
        total: Long
    ): Destination {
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
            if (total > 0) {
                try {
                    channel.write(ByteBuffer.wrap(byteArrayOf(0)), total - 1)
                } catch (e: Exception) {
                    // Disk-full surfaces here on some devices; otherwise on write.
                    throw IOException("জায়গা নেই: ${e.message}")
                }
            }
            Destination(channel, uri, null, pfd)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            val raf = RandomAccessFile(file, "rw")
            if (total > 0) raf.setLength(total)
            Destination(raf.channel, null, file, null)
        }
    }

    private fun openDestination(context: Context, entity: DownloadEntity): Destination {
        return if (entity.fileUri != null) {
            val uri = Uri.parse(entity.fileUri)
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Cannot reopen download file")
            Destination(FileOutputStream(pfd.fileDescriptor).channel, uri, null, pfd)
        } else {
            val file = File(entity.filePath ?: throw IOException("No file path"))
            val raf = RandomAccessFile(file, "rw")
            Destination(raf.channel, null, file, null)
        }
    }

    private fun deleteDestination(context: Context, entity: DownloadEntity) {
        try {
            if (entity.fileUri != null) {
                context.contentResolver.delete(Uri.parse(entity.fileUri), null, null)
            } else if (entity.filePath != null) {
                File(entity.filePath).delete()
            }
        } catch (e: Exception) { /* skip */ }
    }

    private fun checkFreeSpace(context: Context, total: Long) {
        try {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStorageDirectory()
            val stat = StatFs(dir.path)
            val free = stat.availableBytes
            if (free in 1 until total) throw IOException("জায়গা নেই")
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) { /* skip check */ }
    }

    private fun parseFileName(contentDisposition: String?, url: String, mimeType: String?): String {
        contentDisposition?.let { cd ->
            val star = Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
                .find(cd)?.groupValues?.getOrNull(1)
            if (star != null) {
                try { return URLDecoder.decode(star, "UTF-8").sanitizeFileName() } catch (e: Exception) { /* fall through */ }
            }
            val quoted = Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                .find(cd)?.groupValues?.getOrNull(1)
            if (quoted != null) return quoted.sanitizeFileName()
            val plain = Regex("filename\\s*=\\s*([^;\\s]+)", RegexOption.IGNORE_CASE)
                .find(cd)?.groupValues?.getOrNull(1)
            if (plain != null) return plain.sanitizeFileName()
        }
        return URLUtil.guessFileName(url, contentDisposition, mimeType).sanitizeFileName()
    }

    private fun String.sanitizeFileName(): String =
        replace('/', '_').replace('\\', '_').trim().takeIf { it.isNotEmpty() } ?: "download"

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

    private fun mediaStoreNameExists(context: Context, name: String): Boolean {
        return try {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(name),
                null
            )?.use { it.moveToFirst() } ?: false
        } catch (e: Exception) {
            false
        }
    }

    // ---- parallel download ----

    private suspend fun downloadAll(
        context: Context,
        dao: DownloadDao,
        entity: DownloadEntity,
        dest: Destination,
        segments: List<SegmentEntity>,
        headers: Map<String, String>
    ) {
        val states = segments.map {
            SegState(it.id, it.start, it.end, it.downloaded)
        }.toMutableList()
        val totalDownloaded = AtomicLong(states.sumOf { it.downloaded })
        val workerCap = AtomicInteger(
            if (entity.totalBytes > 0) {
                connectionsFor(entity.totalBytes, DownloadPrefs.getMaxConnections(context))
            } else {
                1
            }
        )
        val activeWorkers = AtomicInteger(0)
        val segMutex = Mutex()
        val speedTracker = SpeedTracker()
        val total = entity.totalBytes
        var lastNotifyMs = 0L

        val onBytes: suspend (Int) -> Unit = { bytes -> 
            val now = System.currentTimeMillis()
            totalDownloaded.addAndGet(bytes.toLong())
            speedTracker.add(now, totalDownloaded.get())
            // Persist each segment's progress at most every 1 s / 1 MB.
            var needEntityPersist = false
            for (s in states) {
                if (now - s.lastPersistMs >= PERSIST_INTERVAL_MS ||
                    s.downloaded - s.lastPersistedBytes >= PERSIST_MIN_BYTES
                ) {
                    if (s.downloaded != s.lastPersistedBytes) {
                        dao.setSegmentDownloaded(s.dbId, s.downloaded)
                        s.lastPersistedBytes = s.downloaded
                        needEntityPersist = true
                    }
                    s.lastPersistMs = now
                }
            }
            // Notification + live stats at most every 500 ms.
            if (now - lastNotifyMs >= 500) {
                lastNotifyMs = now
                dao.setDownloaded(entity.id, totalDownloaded.get())
                val speed = speedTracker.speedBytesPerSec()
                val eta = if (speed > 0 && total > 0) {
                    (total - totalDownloaded.get()) / speed
                } else {
                    -1
                }
                val stats = LiveStats(speed, eta, totalDownloaded.get())
                synchronized(liveStats) { liveStats[entity.id] = stats }
                val snapshot = dao.getById(entity.id)
                if (snapshot != null) {
                    DownloadNotifier.updateProgress(context, snapshot, stats)
                }
            } else if (needEntityPersist) {
                dao.setDownloaded(entity.id, totalDownloaded.get())
            }
        }

        val pickSegment: suspend () -> SegState? = {
            segMutex.withLock {
                // 1) an untouched segment with bytes left
                states.firstOrNull { !it.claimed && it.remaining > 0 }?.also {
                    it.claimed = true
                } ?: run {
                    // 2) work stealing: split the largest remaining segment in half
                    val victim = states.filter { it.remaining > STEAL_MIN_REMAINING }
                        .maxByOrNull { it.remaining }
                    if (victim == null) {
                        null
                    } else {
                        val mid = victim.start + victim.downloaded + victim.remaining / 2
                        if (mid >= victim.end) {
                            null
                        } else {
                            val oldEnd = victim.end
                            val newId = dao.insertSegment(
                                SegmentEntity(
                                    downloadId = entity.id, start = mid, end = oldEnd
                                )
                            )
                            dao.setSegmentEnd(victim.dbId, mid - 1)
                            victim.end = mid - 1
                            val stolen = SegState(newId, mid, oldEnd, 0, claimed = true)
                            states.add(stolen)
                            stolen
                        }
                    }
                }
            }
        }

        kotlinx.coroutines.coroutineScope {
            val workerCount = min(
                workerCap.get(),
                states.count { it.remaining > 0 }.coerceAtLeast(1)
            )
            repeat(workerCount) {
                launch {
                    activeWorkers.incrementAndGet()
                    try {
                        while (true) {
                            ensureActive()
                            // Halved cap (429/403/503): extra workers exit.
                            if (activeWorkers.get() > workerCap.get()) return@launch
                            val seg = pickSegment() ?: break
                            downloadSegment(
                                dao, entity, dest, seg, headers, workerCap, onBytes
                            )
                        }
                    } finally {
                        activeWorkers.decrementAndGet()
                    }
                }
            }
        }

        // Final persist.
        for (s in states) {
            if (s.downloaded != s.lastPersistedBytes) {
                dao.setSegmentDownloaded(s.dbId, s.downloaded)
            }
        }
        dao.setDownloaded(entity.id, totalDownloaded.get())
    }

    /** Downloads one segment with up to 3 attempts (backoff 1s, 2s, 4s). */
    private suspend fun downloadSegment(
        dao: DownloadDao,
        entity: DownloadEntity,
        dest: Destination,
        seg: SegState,
        headers: Map<String, String>,
        workerCap: AtomicInteger,
        onBytes: suspend (Int) -> Unit
    ) {
        var attempt = 0
        var lastError: Exception? = null
        while (attempt < 3) {
            attempt++
            try {
                downloadSegmentOnce(dao, entity, dest, seg, headers, workerCap, onBytes)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: FileChangedException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < 3) delay(longArrayOf(1000L, 2000L, 4000L)[attempt - 1])
            }
        }
        throw lastError ?: IOException("Download failed")
    }

    private suspend fun downloadSegmentOnce(
        dao: DownloadDao,
        entity: DownloadEntity,
        dest: Destination,
        seg: SegState,
        headers: Map<String, String>,
        workerCap: AtomicInteger,
        onBytes: suspend (Int) -> Unit
    ) {
        val startPos = seg.start + seg.downloaded
        val range = if (seg.end == Long.MAX_VALUE) {
            "bytes=$startPos-"
        } else {
            "bytes=$startPos-${seg.end}"
        }
        val builder = Request.Builder().url(entity.url).header("Range", range)
            .applyHeaders(headers)
        if (entity.etag != null) builder.header("If-Range", entity.etag)
        val response = executeCall(builder.build())
        try {
            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion {
                try { response.close() } catch (e: Exception) { /* skip */ }
            }
            when (response.code) {
                206 -> {
                    // Content-Range must start where we asked, else restart the segment.
                    val first = response.header("Content-Range")
                        ?.substringAfter("bytes ", "")
                        ?.substringBefore('-')
                        ?.toLongOrNull()
                    if (first != null && first != startPos) {
                        seg.downloaded = 0
                        dao.setSegmentDownloaded(seg.dbId, 0)
                        throw IOException("Range mismatch (expected $startPos, got $first)")
                    }
                    val totalInRange = response.header("Content-Range")
                        ?.substringAfter('/', "")
                        ?.toLongOrNull()
                    if (totalInRange != null && entity.totalBytes > 0 &&
                        totalInRange != entity.totalBytes
                    ) {
                        throw FileChangedException()
                    }
                    streamBody(response, dest, seg, onBytes)
                }
                200 -> throw FileChangedException()
                416 -> {
                    // Already complete (or range invalid): verify by size, else restart.
                    if (seg.remaining == 0L) return
                    seg.downloaded = 0
                    dao.setSegmentDownloaded(seg.dbId, 0)
                    throw IOException("HTTP 416")
                }
                429, 403, 503 -> {
                    workerCap.set((workerCap.get() / 2).coerceAtLeast(1))
                    throw IOException("HTTP ${response.code}")
                }
                else -> throw IOException("HTTP ${response.code}")
            }
        } finally {
            try { response.close() } catch (e: Exception) { /* skip */ }
        }
    }

    private suspend fun streamBody(
        response: Response,
        dest: Destination,
        seg: SegState,
        onBytes: suspend (Int) -> Unit
    ) {
        val body = response.body ?: throw IOException("Empty response")
        val input = body.byteStream()
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val read = withContext(Dispatchers.IO) { input.read(buffer) }
                if (read <= 0) break
                var toWrite = read
                if (seg.end != Long.MAX_VALUE) {
                    val pos = seg.start + seg.downloaded
                    val left = (seg.end - pos + 1).coerceAtLeast(0)
                    toWrite = min(read, left.toInt())
                    if (toWrite <= 0) break
                }
                val pos = seg.start + seg.downloaded
                dest.write(buffer, toWrite, pos)
                seg.downloaded += toWrite
                onBytes(toWrite)
                if (seg.end != Long.MAX_VALUE && seg.start + seg.downloaded > seg.end) break
            }
        } finally {
            try { input.close() } catch (e: Exception) { /* skip */ }
        }
    }

    /** OkHttp call as a suspend function (cancellable). */
    private suspend fun executeCall(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resume(response)
                }
            })
        }
}
