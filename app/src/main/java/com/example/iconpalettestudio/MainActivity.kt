package com.example.iconpalettestudio

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null

        if (result.resultCode != Activity.RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data
        val clipData = data?.clipData
        if (clipData != null && clipData.itemCount > 0) {
            val uris = Array(clipData.itemCount) { idx -> clipData.getItemAt(idx).uri }
            callback.onReceiveValue(uris)
        } else {
            val singleUri = data?.data
            if (singleUri != null) {
                callback.onReceiveValue(arrayOf(singleUri))
            } else {
                callback.onReceiveValue(null)
            }
        }
    }


    // ---------- Импорт иконок из папки (SAF: ACTION_OPEN_DOCUMENT_TREE) ----------

    private class FolderImage(
        val uri: Uri,
        val displayName: String, // исходное имя файла (COLUMN_DISPLAY_NAME), без изменений
        val relDir: String,      // относительный путь подпапки внутри выбранного каталога
        val mime: String?
    )

    private val folderScanActive = AtomicBoolean(false)

    private val folderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri == null) {
            runJs("window.onFolderCancelled&&window.onFolderCancelled()")
            return@registerForActivityResult
        }
        persistTreePermission(treeUri)
        startFolderScan(treeUri)
    }

    private companion object {
        const val PREFS_NAME = "icon_palette_prefs"
        const val KEY_LAST_TREE = "last_tree_uri"
        const val FOLDER_MAX_FILES = 2000
        const val FOLDER_MAX_DEPTH = 8
        const val FOLDER_MAX_FILE_BYTES = 12 * 1024 * 1024 // файлы больше не читаем
        const val FOLDER_MAX_DIMENSION = 1024              // больше по стороне -> уменьшаем при декодировании
        const val FOLDER_BATCH_ITEMS = 12
        const val FOLDER_BATCH_BYTES = 1_500_000
        val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    }

    private fun runJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    /** Ждём выполнения скрипта, чтобы фоновый поток не копил в очереди десятки МБ строк. */
    private fun runJsAndWait(script: String) {
        val latch = CountDownLatch(1)
        runOnUiThread {
            if (isFinishing || isDestroyed) {
                latch.countDown()
            } else {
                webView.evaluateJavascript(script, ValueCallback<String> { latch.countDown() })
            }
        }
        latch.await(20, TimeUnit.SECONDS)
    }

    private fun persistTreePermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val prev = prefs.getString(KEY_LAST_TREE, null)
            if (prev != null && prev != uri.toString()) {
                // Лимит на число постоянных разрешений ограничен: освобождаем прежнее.
                try {
                    contentResolver.releasePersistableUriPermission(
                        Uri.parse(prev), Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
            }
            prefs.edit().putString(KEY_LAST_TREE, uri.toString()).apply()
        } catch (_: Exception) {
            // Постоянное разрешение не выдано - для текущего импорта временного доступа достаточно.
        }
    }

    private fun isSupportedImage(name: String, mime: String?): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in IMAGE_EXTENSIONS) return true
        return mime == "image/png" || mime == "image/jpeg" || mime == "image/webp"
    }

    /** Рекурсивно собирает только метаданные (без чтения содержимого). Возвращает true, если сработал лимит. */
    private fun collectFolderImages(treeUri: Uri, out: MutableList<FolderImage>): Boolean {
        var truncated = false

        fun walk(docId: String, relDir: String, depth: Int) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val subDirs = ArrayList<Pair<String, String>>()
            try {
                contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                    ),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            subDirs.add(Pair(id, name))
                        } else if (isSupportedImage(name, mime)) {
                            if (out.size >= FOLDER_MAX_FILES) {
                                truncated = true
                            } else {
                                out.add(
                                    FolderImage(
                                        DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                                        name, relDir, mime
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            for ((id, name) in subDirs) {
                if (depth + 1 > FOLDER_MAX_DEPTH) {
                    truncated = true
                    continue
                }
                walk(id, if (relDir.isEmpty()) name else "$relDir/$name", depth + 1)
            }
        }

        walk(DocumentsContract.getTreeDocumentId(treeUri), "", 0)
        return truncated
    }

    private fun queryTreeRootName(treeUri: Uri): String {
        return try {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri)
            )
            contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "папка"
        } catch (_: Exception) {
            "папка"
        }
    }

    private fun readBounded(uri: Uri, maxBytes: Int): ByteArray? {
        return contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    /**
     * Читает файл и готовит его для WebView.
     * Размеры сначала читаются без выделения памяти под пиксели (inJustDecodeBounds).
     * Маленькие картинки передаются как есть (без перекодирования и потери качества),
     * крупные декодируются с inSampleSize и перекодируются в PNG; Bitmap всегда recycle().
     */
    private fun prepareFolderImage(img: FolderImage): Pair<ByteArray, String>? {
        val raw = try {
            readBounded(img.uri, FOLDER_MAX_FILE_BYTES)
        } catch (_: Exception) {
            null
        } ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        val mime = bounds.outMimeType ?: img.mime ?: "image/png"

        val longSide = maxOf(w, h)
        if (longSide <= FOLDER_MAX_DIMENSION) {
            return Pair(raw, mime)
        }

        var sample = 1
        while (longSide / sample > FOLDER_MAX_DIMENSION) sample *= 2

        var bitmap: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
            bitmap = decoded
            val baos = ByteArrayOutputStream()
            decoded.compress(Bitmap.CompressFormat.PNG, 100, baos)
            Pair(baos.toByteArray(), "image/png")
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        } finally {
            bitmap?.recycle()
        }
    }

    private fun flushFolderBatch(batch: JSONArray) {
        // JSONObject.quote даёт корректный JS-строковый литерал; на стороне JS - JSON.parse.
        runJsAndWait("window.onFolderBatch&&window.onFolderBatch(${JSONObject.quote(batch.toString())})")
    }

    private fun startFolderScan(treeUri: Uri) {
        if (!folderScanActive.compareAndSet(false, true)) {
            runOnUiThread {
                Toast.makeText(this, "Импорт папки уже выполняется", Toast.LENGTH_SHORT).show()
            }
            return
        }
        Thread({
            var sent = 0
            var failed = 0
            var truncated = false
            try {
                val images = ArrayList<FolderImage>()
                truncated = collectFolderImages(treeUri, images)
                val folderName = queryTreeRootName(treeUri)
                runJsAndWait(
                    "window.onFolderBegin&&window.onFolderBegin(${images.size},${JSONObject.quote(folderName)})"
                )

                var batch = JSONArray()
                var batchBytes = 0
                for (img in images) {
                    if (isFinishing || isDestroyed) break
                    val prepared = prepareFolderImage(img)
                    if (prepared == null) {
                        failed++
                        continue
                    }
                    val bytes = prepared.first
                    batch.put(JSONObject().apply {
                        put("name", img.displayName) // исходное имя без изменений
                        put(
                            "path",
                            if (img.relDir.isEmpty()) img.displayName else img.relDir + "/" + img.displayName
                        )
                        put("mime", prepared.second)
                        put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    })
                    sent++
                    batchBytes += bytes.size
                    if (batch.length() >= FOLDER_BATCH_ITEMS || batchBytes >= FOLDER_BATCH_BYTES) {
                        flushFolderBatch(batch)
                        batch = JSONArray()
                        batchBytes = 0
                    }
                }
                if (batch.length() > 0) flushFolderBatch(batch)
            } catch (_: Throwable) {
                // в том числе OutOfMemoryError: отдаём то, что уже успели передать
            } finally {
                folderScanActive.set(false)
                runJs("window.onFolderEnd&&window.onFolderEnd($sent,$failed,$truncated)")
            }
        }, "folder-scan").start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = true
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("file://") || url.startsWith("data:") || url.startsWith("blob:")) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = newProgress
                } else {
                    progressBar.visibility = View.GONE
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val acceptTypes = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() }?.toTypedArray()
                val isImageOnly = acceptTypes != null && acceptTypes.isNotEmpty() &&
                    acceptTypes.all { it.startsWith("image/") }
                val intent = if (isImageOnly) {
                    Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                } else {
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }

                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Выберите иконки, ZIP или MTZ"))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                return super.onConsoleMessage(consoleMessage)
            }
        }

        webView.setDownloadListener(DownloadListener { url, _, _, mimeType, _ ->
            if (url.startsWith("data:")) {
                val commaIdx = url.indexOf(",")
                if (commaIdx != -1) {
                    val header = url.substring(5, commaIdx)
                    val base64Data = url.substring(commaIdx + 1)
                    val isBase64 = header.contains(";base64")
                    val resolvedMime = header.substringBefore(";").ifEmpty { mimeType ?: "application/octet-stream" }
                    val ext = when {
                        resolvedMime.contains("zip") -> "zip"
                        resolvedMime.contains("png") -> "png"
                        else -> "bin"
                    }
                    val bytes = if (isBase64) {
                        Base64.decode(base64Data, Base64.DEFAULT)
                    } else {
                        Uri.decode(base64Data).toByteArray(Charsets.UTF_8)
                    }
                    saveBytesToDownloads("recolored_export.$ext", resolvedMime, bytes, shareAfter = true)
                }
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun saveBytesToDownloads(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        shareAfter: Boolean
    ): File? {
        // Исходное имя сохраняется; убираем только символы, недопустимые в имени файла.
        val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "icon.png" }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = Environment.DIRECTORY_DOWNLOADS + "/IconPaletteStudio"
                // Повторный экспорт с тем же именем перезаписывает наш прежний файл,
                // а не создаёт "имя (1).png".
                var written = false
                val existing = findOwnDownload(safeName, "$relPath/")
                if (existing != null) {
                    try {
                        contentResolver.openOutputStream(existing, "wt")?.use {
                            it.write(bytes)
                            written = true
                        }
                    } catch (_: Exception) {
                        written = false
                    }
                }
                if (!written) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "IconPaletteStudio"
                )
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, safeName)
                FileOutputStream(outFile).use { it.write(bytes) }
            }

            val exportDir = File(cacheDir, "exports").apply { if (!exists()) mkdirs() }
            val cacheFile = File(exportDir, safeName)
            FileOutputStream(cacheFile).use { it.write(bytes) }

            runOnUiThread {
                Toast.makeText(
                    this,
                    "Сохранено в Загрузки/IconPaletteStudio/$safeName",
                    Toast.LENGTH_LONG
                ).show()
                if (shareAfter) {
                    shareFile(cacheFile, mimeType)
                }
            }
            cacheFile
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "Ошибка сохранения: ${e.message}", Toast.LENGTH_LONG).show()
            }
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun findOwnDownload(displayName: String, relPathWithSlash: String): Uri? {
        return try {
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                arrayOf(displayName, relPathWithSlash),
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun shareFile(file: File, mimeType: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Сохранить или открыть файл"))
        } catch (_: Exception) {
        }
    }

    inner class AndroidBridge {
        /** Открывает системный выбор папки; результат приходит в JS через window.onFolderBegin/Batch/End. */
        @JavascriptInterface
        fun pickFolder() {
            runOnUiThread {
                if (folderScanActive.get()) {
                    Toast.makeText(this@MainActivity, "Импорт папки уже выполняется", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                try {
                    folderLauncher.launch(null)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Не удалось открыть выбор папки: ${e.message}", Toast.LENGTH_LONG).show()
                    runJs("window.onFolderCancelled&&window.onFolderCancelled()")
                }
            }
        }

        @JavascriptInterface
        fun saveBase64File(fileName: String, mimeType: String, base64Payload: String, shareAfter: Boolean) {
            val cleanBase64 = base64Payload.substringAfter(",", base64Payload)
            val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)
            saveBytesToDownloads(fileName, mimeType, bytes, shareAfter)
        }

        private fun readEntryBounded(zis: ZipInputStream, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = zis.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    return null
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        @JavascriptInterface
        fun extractArchiveBase64(base64Archive: String): String {
            return try {
                if (base64Archive.length > 110_000_000) return "[]"
                val clean = base64Archive.substringAfter(",", base64Archive)
                val bytes = Base64.decode(clean, Base64.DEFAULT)
                if (bytes.size < 4 || bytes.size > 80_000_000) return "[]"

                val result = JSONArray()
                var extractedCount = 0
                val maxIcons = 600

                fun scanZip(zipBytes: ByteArray, depth: Int) {
                    if (depth > 4 || extractedCount >= maxIcons) return
                    try {
                        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                            while (extractedCount < maxIcons) {
                                val entry = try {
                                    zis.nextEntry
                                } catch (_: Exception) {
                                    break
                                } ?: break

                                try {
                                    if (!entry.isDirectory) {
                                        val normName = entry.name.trimStart('/', '\\')
                                        val lower = normName.lowercase()
                                        val isNestedIcons = Regex("(^|/)icons(\\.zip)?$").containsMatchIn(lower)
                                        val isImgExt = lower.endsWith(".png") ||
                                            lower.endsWith(".jpg") ||
                                            lower.endsWith(".jpeg") ||
                                            lower.endsWith(".webp")
                                        val isSkippable = lower.endsWith(".xml") ||
                                            lower.endsWith(".json") ||
                                            lower.endsWith(".txt") ||
                                            lower.endsWith(".md") ||
                                            lower.endsWith(".prop") ||
                                            lower.endsWith(".mp4") ||
                                            lower.endsWith(".mp3") ||
                                            lower.endsWith(".ogg") ||
                                            lower.endsWith(".ttf") ||
                                            lower.endsWith(".otf") ||
                                            lower.contains("preview/") ||
                                            lower.contains("wallpaper/")

                                        if (!isSkippable) {
                                            val bound = if (isNestedIcons) 60_000_000 else 4_000_000
                                            val entryBytes = readEntryBounded(zis, bound)
                                            val minSize = if (lower.contains("drawable") || lower.contains("icons/")) 4 else 12
                                            if (entryBytes != null && entryBytes.size >= minSize) {
                                                val isZipSig = entryBytes[0] == 0x50.toByte() && entryBytes[1] == 0x4B.toByte()
                                                if ((isNestedIcons || isZipSig) && !isImgExt) {
                                                    scanZip(entryBytes, depth + 1)
                                                } else {
                                                    val isPng = entryBytes[0] == 0x89.toByte() &&
                                                        entryBytes[1] == 0x50.toByte() &&
                                                        entryBytes[2] == 0x4E.toByte() &&
                                                        entryBytes[3] == 0x47.toByte()
                                                    val isJpg = entryBytes[0] == 0xFF.toByte() && entryBytes[1] == 0xD8.toByte()
                                                    val isWebp = entryBytes.size >= 12 &&
                                                        entryBytes[8] == 0x57.toByte() &&
                                                        entryBytes[9] == 0x45.toByte() &&
                                                        entryBytes[10] == 0x42.toByte() &&
                                                        entryBytes[11] == 0x50.toByte()
                                                    val inDrawable = lower.contains("drawable") || lower.contains("icons/")

                                                    if (isPng || isJpg || isWebp || inDrawable) {
                                                        val mime = when {
                                                            isJpg -> "image/jpeg"
                                                            isWebp -> "image/webp"
                                                            else -> "image/png"
                                                        }
                                                        val obj = JSONObject().apply {
                                                            put("name", normName)
                                                            put("mime", mime)
                                                            put("base64", Base64.encodeToString(entryBytes, Base64.NO_WRAP))
                                                        }
                                                        result.put(obj)
                                                        extractedCount++
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } catch (_: Exception) {
                                }

                                try {
                                    zis.closeEntry()
                                } catch (_: Exception) {
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                scanZip(bytes, 0)
                result.toString()
            } catch (_: OutOfMemoryError) {
                "[]"
            } catch (_: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun saveMtzFromJson(fileName: String, templateBase64: String, iconsJson: String, shareAfter: Boolean) {
            try {
                val arr = JSONArray(iconsJson)
                val recoloredByPath = HashMap<String, ByteArray>()
                val recoloredByBase = HashMap<String, ByteArray>()
                val allRecolored = ArrayList<Pair<String, ByteArray>>()

                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val path = obj.optString("path", "").trimStart('/', '\\')
                    val name = obj.optString("name", "icon.png").substringAfterLast('/').substringAfterLast('\\')
                    val b64 = obj.optString("base64", "").substringAfter(",")
                    if (b64.isEmpty()) continue
                    val data = Base64.decode(b64, Base64.DEFAULT)
                    val targetPath = if (path.isNotEmpty()) path else "res/drawable-xxhdpi/$name"
                    recoloredByPath[targetPath.lowercase()] = data
                    recoloredByBase[name.lowercase()] = data
                    allRecolored.add(Pair(targetPath, data))
                }

                fun buildInnerIconsZip(existingInnerBytes: ByteArray?): ByteArray {
                    val baos = ByteArrayOutputStream()
                    val writtenPaths = HashSet<String>()
                    ZipOutputStream(baos).use { zos ->
                        if (existingInnerBytes != null && existingInnerBytes.size >= 4) {
                            try {
                                ZipInputStream(ByteArrayInputStream(existingInnerBytes)).use { zis ->
                                    var entry = zis.nextEntry
                                    while (entry != null) {
                                        if (!entry.isDirectory) {
                                            val origName = entry.name
                                            val lower = origName.trimStart('/', '\\').lowercase()
                                            val base = lower.substringAfterLast('/')
                                            val origBytes = zis.readBytes()
                                            val replacement = recoloredByPath[lower]
                                                ?: if (lower.contains("drawable")) recoloredByBase[base] else null
                                            zos.putNextEntry(ZipEntry(origName))
                                            zos.write(replacement ?: origBytes)
                                            zos.closeEntry()
                                            writtenPaths.add(lower)
                                        }
                                        zis.closeEntry()
                                        entry = zis.nextEntry
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }

                        for ((targetPath, data) in allRecolored) {
                            val norm = targetPath.trimStart('/', '\\')
                            if (!writtenPaths.contains(norm.lowercase())) {
                                zos.putNextEntry(ZipEntry(norm))
                                zos.write(data)
                                zos.closeEntry()
                                writtenPaths.add(norm.lowercase())
                            }
                            val base = norm.substringAfterLast('/')
                            val xxhdpiPath = "res/drawable-xxhdpi/$base"
                            if (!writtenPaths.contains(xxhdpiPath.lowercase())) {
                                zos.putNextEntry(ZipEntry(xxhdpiPath))
                                zos.write(data)
                                zos.closeEntry()
                                writtenPaths.add(xxhdpiPath.lowercase())
                            }
                        }
                    }
                    return baos.toByteArray()
                }

                val outerBaos = ByteArrayOutputStream()
                var wroteIconsEntry = false
                var hasDescription = false

                ZipOutputStream(outerBaos).use { outerZos ->
                    if (templateBase64.isNotEmpty()) {
                        val tplBytes = Base64.decode(templateBase64.substringAfter(","), Base64.DEFAULT)
                        if (tplBytes.size >= 4) {
                            try {
                                ZipInputStream(ByteArrayInputStream(tplBytes)).use { tplZis ->
                                    var entry = tplZis.nextEntry
                                    while (entry != null) {
                                        if (!entry.isDirectory) {
                                            val eName = entry.name
                                            val lower = eName.trimStart('/', '\\').lowercase()
                                            val eBytes = tplZis.readBytes()
                                            if (lower == "description.xml") hasDescription = true
                                            if (Regex("(^|/)icons(\\.zip)?$").containsMatchIn(lower)) {
                                                val newInner = buildInnerIconsZip(eBytes)
                                                outerZos.putNextEntry(ZipEntry(eName))
                                                outerZos.write(newInner)
                                                outerZos.closeEntry()
                                                wroteIconsEntry = true
                                            } else {
                                                outerZos.putNextEntry(ZipEntry(eName))
                                                outerZos.write(eBytes)
                                                outerZos.closeEntry()
                                            }
                                        }
                                        tplZis.closeEntry()
                                        entry = tplZis.nextEntry
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }

                    if (!wroteIconsEntry) {
                        val newInner = buildInnerIconsZip(null)
                        outerZos.putNextEntry(ZipEntry("icons"))
                        outerZos.write(newInner)
                        outerZos.closeEntry()
                    }

                    if (!hasDescription) {
                        val descXml = listOf(
                            "<?xml version=\"1.0\" encoding=\"utf-8\"?>",
                            "<MIUI-Theme>",
                            "  <title>Recolored Icons</title>",
                            "  <designer>Icon Palette Studio</designer>",
                            "  <author>Icon Palette Studio</author>",
                            "  <version>1.0</version>",
                            "  <uiVersion>15</uiVersion>",
                            "</MIUI-Theme>"
                        ).joinToString("\n").toByteArray(Charsets.UTF_8)
                        outerZos.putNextEntry(ZipEntry("description.xml"))
                        outerZos.write(descXml)
                        outerZos.closeEntry()
                    }
                }

                saveBytesToDownloads(fileName, "application/octet-stream", outerBaos.toByteArray(), shareAfter)
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Ошибка сборки MTZ: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
