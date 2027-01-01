package com.example

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import java.text.Normalizer
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import android.graphics.Bitmap

class MainActivity : ComponentActivity() {

  companion object {
    var instance: MainActivity? = null
      private set
  }

  var currentTrackTitle: String = "SoundWave"
  var currentTrackArtist: String = "Tocando agora"
  @Volatile var isAudioPlaying: Boolean = false
  @Volatile private var mediaServiceStoppedByUser: Boolean = false
  var currentCoverUrl: String = ""

  private var lastDispatchedTitle: String = ""
  private var lastDispatchedArtist: String = ""
  private var lastDispatchedPlaying: Boolean = false
  private var lastDispatchedCover: String = ""
  private var lastDispatchedDurationMs: Long = -1L
  private var lastDispatchedPosMs: Long = -1L
  private var lastDispatchedAtMs: Long = 0L

  private var webView: WebView? = null
  private lateinit var container: FrameLayout
  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private val torrentBridge = AndroidTorrentBridge()
  private val failedEmbeddedArtCache = java.util.Collections.synchronizedSet(mutableSetOf<String>())
  @Volatile private var tvModeActive: Boolean = false
  @Volatile private var tvEditingTextInput: Boolean = false
  @Volatile private var webAudioKeepAliveRequired: Boolean = false
  @Volatile private var lowPowerSafeModeActive: Boolean = false
  private val renderCrashTimestamps = mutableListOf<Long>()
  private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
  private var pendingWebViewRecoveryRunnable: Runnable? = null

  fun isAndroidTvDevice(): Boolean {
    return try {
      val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
      val isTvUiMode = uiModeManager?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
      val hasLeanback = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
      val noTouchscreen = !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
      isTvUiMode || hasLeanback || noTouchscreen
    } catch (_: Exception) {
      false
    }
  }

  fun resolveEffectiveTvMode(): Boolean {
    val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
    return when (prefs.getString("tv_mode_pref", "auto")) {
      "tv" -> true
      "mobile" -> false
      else -> isAndroidTvDevice()
    }
  }

  private fun hasAudioStoragePermissionInternal(): Boolean {
    return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
      checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) ==
          android.content.pm.PackageManager.PERMISSION_GRANTED
    } else {
      checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
          android.content.pm.PackageManager.PERMISSION_GRANTED
    }
  }

  fun isGenericCollectionFolder(name: String?): Boolean {
    if (name.isNullOrBlank()) return true
    val s = name.trim().lowercase()
    val genericNames = listOf(
        "download", "downloads", "soundwave", "downloads (soundwave)",
        "soulseek", "soulseek downloads", "soulseek (slskd)", "offline",
        "musica", "música", "musicas", "músicas", "music",
        "memória interna", "memoria interna", "armazenamento interno", "storage",
        "internal storage", "geral", "downloads & arquivos", "arquivos selecionados",
        "pasta selecionada", "bluetooth", "telegram", "whatsapp audio", "whatsapp",
        "0", "emulated"
    )
    return genericNames.any { s == it || s.startsWith("$it/") || s.endsWith("/$it") || s.contains("soundwave") || s.contains("soulseek") }
  }

  private fun scanDirectoryFilesInternal(dirPath: String, isSyncMode: Boolean) {
    val rootDir = File(dirPath)
    if (!rootDir.exists() || !rootDir.isDirectory) {
      runOnUiThread {
        Toast.makeText(this@MainActivity, "Pasta não encontrada: $dirPath", Toast.LENGTH_SHORT).show()
      }
      return
    }
    lifecycleScope.launch(Dispatchers.IO) {
      val jsonArray = org.json.JSONArray()
      val audioRegex = Regex(".*\\.(mp3|flac|wav|m4a|aac|ogg|wma|opus|3gp|mp4)$", RegexOption.IGNORE_CASE)
      val imageRegex = Regex(".*\\.(jpg|jpeg|png|webp|bmp|gif|jfif|heic)$", RegexOption.IGNORE_CASE)

      fun walkFolder(dir: File, inheritedCover: String?) {
        if (jsonArray.length() >= 2000) return
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return
        val subdirs = mutableListOf<File>()
        val audioFiles = mutableListOf<File>()
        val imageFiles = mutableListOf<File>()

        for (child in children) {
          val name = child.name
          if (name.startsWith(".")) continue
          if (child.isDirectory) {
            if (name.equals("Android", true)) continue
            subdirs.add(child)
          } else if (child.isFile) {
            if (audioRegex.matches(name)) {
              audioFiles.add(child)
            } else if (imageRegex.matches(name)) {
              imageFiles.add(child)
            }
          }
        }

        val folderName = dir.name.ifEmpty { "Pasta Selecionada" }
        val isGenericFolder = isGenericCollectionFolder(folderName)

        var folderCoverUrl: String? = null
        if (!isGenericFolder && imageFiles.isNotEmpty()) {
          val bestImg = imageFiles.find { f ->
            val n = f.name.lowercase()
            n.contains("cover") || n.contains("folder") || n.contains("album") ||
                n.contains("front") || n.contains("capa") || n.contains("art") || n.contains("thumb")
          }
          if (bestImg != null) {
            folderCoverUrl = "https://soundwave.local/cover?uri=" +
                URLEncoder.encode(Uri.fromFile(bestImg).toString(), "UTF-8")
          }
        }
        if (folderCoverUrl == null && !isGenericFolder) folderCoverUrl = inheritedCover

        var defaultArtist = "Arquivo Local"
        var defaultAlbum = folderName
        if (folderName.contains(" - ")) {
          defaultArtist = folderName.substringBefore(" - ").trim()
          defaultAlbum = folderName.substringAfter(" - ").trim()
        }

        audioFiles.sortBy { it.name.lowercase() }
        for (file in audioFiles) {
          if (jsonArray.length() >= 2000) break
          val fileUriStr = Uri.fromFile(file).toString()
          val rawTitle = file.nameWithoutExtension
          var title = rawTitle
          var artist = defaultArtist
          var album = defaultAlbum
          var durationSec = 0L

          val mmr = android.media.MediaMetadataRetriever()
          try {
            mmr.setDataSource(file.absolutePath)
            val mTitle = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)
            val mArtist = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val mAlbum = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val mDur = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            if (!mTitle.isNullOrBlank() && mTitle != "<unknown>") title = mTitle.trim()
            if (!mArtist.isNullOrBlank() && mArtist != "<unknown>") artist = mArtist.trim()
            if (!mAlbum.isNullOrBlank() && mAlbum != "<unknown>") album = mAlbum.trim()
            if (!mDur.isNullOrBlank()) durationSec = Math.round((mDur.toLongOrNull() ?: 0L) / 1000.0)
          } catch (_: Exception) {
          } finally {
            try { mmr.release() } catch (_: Exception) {}
          }

          val matchingImg = imageFiles.find { it.nameWithoutExtension.equals(rawTitle, ignoreCase = true) }
          val specificCover = if (matchingImg != null) {
            "https://soundwave.local/cover?uri=" + URLEncoder.encode(Uri.fromFile(matchingImg).toString(), "UTF-8")
          } else null

          val audioCoverFallback = "https://soundwave.local/audio_cover?uri=" +
              URLEncoder.encode(fileUriStr, "UTF-8")

          val finalCover = specificCover ?: (if (!isGenericFolder && folderCoverUrl != null) folderCoverUrl else audioCoverFallback)

          val obj = org.json.JSONObject().apply {
            put("id", Math.abs(file.absolutePath.hashCode()))
            put("name", file.name)
            put("title", title)
            put("artist", artist)
            put("album", album)
            put("parentFolder", folderName)
            put("relPath", file.absolutePath)
            put("uri", fileUriStr)
            put("coverUrl", finalCover)
            put("hasFolderCover", specificCover != null || (!isGenericFolder && folderCoverUrl != null))
            put("size", file.length())
            put("duration", durationSec)
          }
          jsonArray.put(obj)
        }

        subdirs.sortBy { it.name.lowercase() }
        val childInheritedCover = if (isGenericFolder) null else folderCoverUrl
        for (sub in subdirs) {
          walkFolder(sub, childInheritedCover)
        }
      }

      walkFolder(rootDir, null)

      withContext(Dispatchers.Main) {
        if (jsonArray.length() == 0) {
          Toast.makeText(this@MainActivity, "Nenhuma música encontrada em ${rootDir.name}.", Toast.LENGTH_SHORT).show()
        }
        val quoted = JSONObject.quote(jsonArray.toString())
        webView?.evaluateJavascript(
            "if (window.onNativeFolderScanned) { window.onNativeFolderScanned($quoted, $isSyncMode, true); }",
            null)
      }
    }
  }

  private var audioManager: android.media.AudioManager? = null
  private var audioFocusRequest: android.media.AudioFocusRequest? = null
  private var resumeOnFocusGain = false

  private fun isPersistentPlaybackPrefEnabled(): Boolean {
    return try {
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .getBoolean("persistent_playback_enabled", false)
    } catch (_: Exception) {
      false
    }
  }

  private fun isNotificationsPrefEnabled(): Boolean {
    return try {
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .getBoolean("notifications_enabled", true)
    } catch (_: Exception) {
      true
    }
  }

  private fun isAudioCachePrefEnabled(): Boolean {
    return try {
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .getBoolean("audio_cache_enabled", true)
    } catch (_: Exception) {
      true
    }
  }

  private fun getAudioCachePrefetchModePref(): String {
    return try {
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .getString("audio_cache_prefetch_mode", "wifi_only") ?: "wifi_only"
    } catch (_: Exception) {
      "wifi_only"
    }
  }

  private fun getAudioCacheMaxMbPref(): Int {
    return try {
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .getInt("audio_cache_max_mb", 1024)
          .coerceIn(100, 10240)
    } catch (_: Exception) {
      1024
    }
  }

  private val audioFocusChangeListener = android.media.AudioManager.OnAudioFocusChangeListener { focusChange ->
    if (isPersistentPlaybackPrefEnabled()) {
      return@OnAudioFocusChangeListener
    }
    when (focusChange) {
      android.media.AudioManager.AUDIOFOCUS_LOSS -> {
        resumeOnFocusGain = false
        runOnUiThread {
          pauseAllPlaybackOnFocusLoss()
        }
      }
      android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
        if (isAudioPlaying || torrentBridge.isNativeAudioPlaying()) {
          resumeOnFocusGain = true
          runOnUiThread {
            pauseAllPlaybackOnFocusLoss()
          }
        }
      }
      android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
        runOnUiThread {
          try {
            torrentBridge.setVolumeNative(0.2f)
          } catch (_: Exception) {}
        }
      }
      android.media.AudioManager.AUDIOFOCUS_GAIN -> {
        runOnUiThread {
          try {
            torrentBridge.setVolumeNative(1.0f)
          } catch (_: Exception) {}
          if (resumeOnFocusGain) {
            resumeOnFocusGain = false
            resumeAllPlaybackOnFocusGain()
          }
        }
      }
    }
  }

  fun requestAudioFocus(): Boolean {
    if (audioManager == null) {
      audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
    }
    val am = audioManager ?: return true

    val result = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
      val focusRequest = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
          .setAudioAttributes(
              android.media.AudioAttributes.Builder()
                  .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                  .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                  .build()
          )
          .setAcceptsDelayedFocusGain(true)
          .setOnAudioFocusChangeListener(audioFocusChangeListener)
          .build()
      audioFocusRequest = focusRequest
      am.requestAudioFocus(focusRequest)
    } else {
      @Suppress("DEPRECATION")
      am.requestAudioFocus(
          audioFocusChangeListener,
          android.media.AudioManager.STREAM_MUSIC,
          android.media.AudioManager.AUDIOFOCUS_GAIN
      )
    }
    return result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
  }

  fun abandonAudioFocus() {
    val am = audioManager ?: return
    try {
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
        audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
      } else {
        @Suppress("DEPRECATION")
        am.abandonAudioFocus(audioFocusChangeListener)
      }
    } catch (_: Exception) {}
  }

  private fun pauseAllPlaybackOnFocusLoss() {
    try {
      isAudioPlaying = false
      torrentBridge.pauseAudioNative()
      webView?.evaluateJavascript(
          "if (typeof window.pausePlaybackExplicit === 'function') { window.pausePlaybackExplicit(); } else if (typeof togglePlay === 'function' && typeof AppState !== 'undefined' && AppState.isPlaying) { togglePlay(); }",
          null)
    } catch (e: Exception) {
      Log.w("SoundWave", "Error pausing playback on focus loss: ${e.message}")
    }
  }

  private fun resumeAllPlaybackOnFocusGain() {
    try {
      if (requestAudioFocus()) {
        webView?.evaluateJavascript(
            "if (typeof window.playPlaybackExplicit === 'function') { window.playPlaybackExplicit(); }",
            null)
      }
    } catch (e: Exception) {
      Log.w("SoundWave", "Error resuming playback on focus gain: ${e.message}")
    }
  }

  private val okHttpClient =
      OkHttpClient.Builder()
          .connectTimeout(20, TimeUnit.SECONDS)
          .readTimeout(30, TimeUnit.SECONDS)
          .followRedirects(true)
          .build()

  private val fastSearchDispatcher =
      Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 16
      }

  private val fastSearchHttpClient =
      okHttpClient.newBuilder()
          .dispatcher(fastSearchDispatcher)
          .connectTimeout(4, TimeUnit.SECONDS)
          .readTimeout(4, TimeUnit.SECONDS)
          .callTimeout(5, TimeUnit.SECONDS)
          .build()

  private val lanFetchHttpClient =
      okHttpClient.newBuilder()
          .connectTimeout(30, TimeUnit.SECONDS)
          .readTimeout(120, TimeUnit.SECONDS)
          .writeTimeout(30, TimeUnit.SECONDS)
          .callTimeout(130, TimeUnit.SECONDS)
          .followRedirects(true)
          .build()

  private val slskdDispatcher =
      Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 16
      }

  private val slskdHttpClient =
      OkHttpClient.Builder()
          .dispatcher(slskdDispatcher)
          .connectionPool(okhttp3.ConnectionPool(8, 20, TimeUnit.SECONDS))
          .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
          .connectTimeout(30, TimeUnit.SECONDS)
          .readTimeout(30, TimeUnit.SECONDS)
          .writeTimeout(30, TimeUnit.SECONDS)
          .callTimeout(35, TimeUnit.SECONDS)
          .retryOnConnectionFailure(true)
          .followRedirects(true)
          .build()

  @Volatile private var lastHttpDebugInfo: String = "idle"

  private fun isLanOrLocalUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.contains("://192.168.") ||
        lower.contains("://10.") ||
        Regex("://172\\.(1[6-9]|2[0-9]|3[0-1])\\.").containsMatchIn(lower) ||
        lower.contains("://127.0.0.1") ||
        lower.contains("://localhost") ||
        lower.contains(":5030/") ||
        lower.contains(":5032/") ||
        lower.endsWith(":5030") ||
        lower.endsWith(":5032") ||
        lower.contains("soundwave.local") ||
        lower.contains("soundwave.app")
  }

  private val ytSearchCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytMusicSongSearchCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytTopAlbumsCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytChartsSongsCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytTopPlaylistsCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytWeeklyReleasesCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytAlbumSearchCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytArtistCollabsCache = ConcurrentHashMap<String, Pair<Long, String>>()
  private val ytAlbumDetailCache = ConcurrentHashMap<String, Pair<Long, String>>()
  @Volatile private var ytApiKeyBlockedUntil: Long = 0L
  private var customVideoView: View? = null
  private var customVideoCallback: WebChromeClient.CustomViewCallback? = null
  @Volatile private var isVideoImmersiveFullscreen: Boolean = false

  private fun hideCustomVideoView() {
    val cv = customVideoView ?: return
    try {
      (cv.parent as? ViewGroup)?.removeView(cv)
    } catch (_: Exception) {}
    customVideoView = null
    try {
      customVideoCallback?.onCustomViewHidden()
    } catch (_: Exception) {}
    customVideoCallback = null
    webView?.visibility = View.VISIBLE
    try {
      requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    } catch (_: Exception) {}
  }

  private fun computeDirSizeBytes(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    if (dir.isFile) return dir.length()
    var total = 0L
    val children = dir.listFiles() ?: return 0L
    for (child in children) {
      total += computeDirSizeBytes(child)
    }
    return total
  }

  private fun clearDirContents(dir: File?) {
    if (dir == null || !dir.exists()) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      try {
        if (child.isDirectory) {
          clearDirContents(child)
          child.delete()
        } else {
          child.delete()
        }
      } catch (_: Exception) {}
    }
  }

  fun pruneAudioStreamCache(maxItems: Int = 200) {
    try {
      val maxBytes = getAudioCacheMaxMbPref().toLong() * 1024L * 1024L
      val audioFiles = cacheDir.listFiles { _, name ->
        name.startsWith("audio_full_") && !name.endsWith(".tmp")
      }?.sortedBy { it.lastModified() }?.toMutableList() ?: return

      var totalBytes = audioFiles.sumOf { it.length() }
      while (audioFiles.isNotEmpty() && (totalBytes > maxBytes || audioFiles.size > maxItems)) {
        val oldest = audioFiles.removeAt(0)
        val len = oldest.length()
        if (oldest.delete()) {
          totalBytes -= len
        }
      }
    } catch (e: Exception) {
      Log.w("SoundWave", "Error pruning audio cache: ${e.message}")
    }
  }

  fun cacheStreamAudioInBackground(url: String, targetFile: File) {
    if (!isAudioCachePrefEnabled()) return
    if (url.startsWith("magnet:") || url.contains("soundwave.app/yt_embed")) return
    lifecycleScope.launch(Dispatchers.IO) {
      try {
        if (targetFile.exists() && targetFile.length() > 50000) return@launch
        val tempFile = File(cacheDir, targetFile.name + ".tmp")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
            .build()
        okHttpClient.newCall(req).execute().use { resp ->
          if (resp.isSuccessful) {
            val body = resp.body ?: return@launch
            FileOutputStream(tempFile).use { out ->
              body.byteStream().copyTo(out)
            }
            if (tempFile.exists() && tempFile.length() > 30000) {
              tempFile.renameTo(targetFile)
              targetFile.setLastModified(System.currentTimeMillis())
              pruneAudioStreamCache()
            } else {
              tempFile.delete()
            }
          }
        }
      } catch (_: Exception) {
        // Background stream caching is non-fatal
      }
    }
  }

  private val notificationPermissionLauncher =
      registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (!isGranted) {
          Log.w("SoundWave", "Notification permission not granted")
        }
      }

  private var pendingScanAfterPermission: Boolean = false

  private val mediaPermissionLauncher: ActivityResultLauncher<Array<String>> =
      registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
        val isGranted = permissions.values.any { it }
        val shouldScan = pendingScanAfterPermission
        pendingScanAfterPermission = false
        if (isGranted) {
          if (shouldScan) {
            scanDeviceMediaStore(false)
          } else {
            webView?.evaluateJavascript(
                "if (typeof window.onAudioPermissionGranted === 'function') { window.onAudioPermissionGranted(); }",
                null)
          }
        } else {
          Toast.makeText(
                  this,
                  "Permissão necessária para listar suas músicas. Conceda acesso nas configurações.",
                  Toast.LENGTH_LONG)
              .show()
          webView?.evaluateJavascript(
              "if (window.onNativeFolderScanCanceled) { window.onNativeFolderScanCanceled(); }",
              null)
        }
      }

  fun requestAudioPermissionOnlyInternal() {
    val permissionsToRequest = mutableListOf<String>()
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
      if (checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) !=
          android.content.pm.PackageManager.PERMISSION_GRANTED) {
        permissionsToRequest.add(android.Manifest.permission.READ_MEDIA_AUDIO)
      }
    } else {
      if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) !=
          android.content.pm.PackageManager.PERMISSION_GRANTED) {
        permissionsToRequest.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
      }
    }

    if (permissionsToRequest.isEmpty()) {
      webView?.evaluateJavascript(
          "if (typeof window.onAudioPermissionGranted === 'function') { window.onAudioPermissionGranted(); }",
          null)
    } else {
      pendingScanAfterPermission = false
      mediaPermissionLauncher.launch(permissionsToRequest.toTypedArray())
    }
  }

  fun requestStoragePermissionsAndScan(isSyncMode: Boolean = false) {
    val permissionsToRequest = mutableListOf<String>()
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
      if (checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) !=
          android.content.pm.PackageManager.PERMISSION_GRANTED) {
        permissionsToRequest.add(android.Manifest.permission.READ_MEDIA_AUDIO)
      }
    } else {
      if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) !=
          android.content.pm.PackageManager.PERMISSION_GRANTED) {
        permissionsToRequest.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
      }
    }

    if (permissionsToRequest.isEmpty()) {
      scanDeviceMediaStore(isSyncMode)
    } else {
      pendingScanAfterPermission = true
      mediaPermissionLauncher.launch(permissionsToRequest.toTypedArray())
    }
  }

  fun scanDeviceMediaStore(isSyncMode: Boolean = false) {
    lifecycleScope.launch(Dispatchers.IO) {
      val jsonArray = org.json.JSONArray()
      val seenUris = mutableSetOf<String>()
      val seenMediaIds = mutableSetOf<Long>()
      val seenNameSize = mutableSetOf<String>()
      val folderImageCache = mutableMapOf<String, String>() // bucketId or relativePath -> coverUrl

      // 0. Pre-scan MediaStore.Images and MediaStore.Files for loose image files in folders
      try {
        val imgProj = mutableListOf(
            android.provider.MediaStore.Images.Media._ID,
            android.provider.MediaStore.Images.Media.DISPLAY_NAME,
            android.provider.MediaStore.Images.Media.BUCKET_ID,
            android.provider.MediaStore.Images.Media.BUCKET_DISPLAY_NAME
        )
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
          imgProj.add(android.provider.MediaStore.Images.Media.RELATIVE_PATH)
        }

        val imagesUri = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        contentResolver.query(imagesUri, imgProj.toTypedArray(), null, null, null)?.use { imgCursor ->
          val idCol = imgCursor.getColumnIndex(android.provider.MediaStore.Images.Media._ID)
          val nameCol = imgCursor.getColumnIndex(android.provider.MediaStore.Images.Media.DISPLAY_NAME)
          val bucketIdCol = imgCursor.getColumnIndex(android.provider.MediaStore.Images.Media.BUCKET_ID)
          val bucketNameCol = imgCursor.getColumnIndex(android.provider.MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
          val relPathCol = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            imgCursor.getColumnIndex(android.provider.MediaStore.Images.Media.RELATIVE_PATH)
          } else -1

          while (imgCursor.moveToNext()) {
            val imgId = if (idCol != -1) imgCursor.getLong(idCol) else 0L
            if (imgId <= 0) continue
            val name = (if (nameCol != -1) imgCursor.getString(nameCol) ?: "" else "").lowercase()
            val bucketId = if (bucketIdCol != -1) imgCursor.getString(bucketIdCol) ?: "" else ""
            val bucketName = (if (bucketNameCol != -1) imgCursor.getString(bucketNameCol) ?: "" else "").trim()
            val relPath = (if (relPathCol != -1) imgCursor.getString(relPathCol) ?: "" else "").trim()

            val imgUri = android.content.ContentUris.withAppendedId(imagesUri, imgId)
            val coverUrl = "https://soundwave.local/cover?uri=" + java.net.URLEncoder.encode(imgUri.toString(), "UTF-8")

            val isGenericBucket = isGenericCollectionFolder(bucketName) || isGenericCollectionFolder(relPath)
            if (!isGenericBucket) {
              val isPriorityCover = name.contains("cover") || name.contains("folder") || name.contains("album") ||
                  name.contains("front") || name.contains("capa") || name.contains("art") || name.contains("thumb")

              if (isPriorityCover) {
                if (bucketId.isNotEmpty()) folderImageCache["bucket_$bucketId"] = coverUrl
                if (bucketName.isNotEmpty()) folderImageCache["name_${bucketName.lowercase()}"] = coverUrl
                if (relPath.isNotEmpty()) folderImageCache["path_${relPath.lowercase()}"] = coverUrl
              }
            }
          }
        }
      } catch (e: Exception) {
        Log.w("SoundWaveMediaStore", "Error pre-scanning loose images: ${e.message}")
      }

      // 1. Query MediaStore.Audio (shared/internal user storage, excluding OS system ringtones/notifications)
      val projectionList = mutableListOf(
          android.provider.MediaStore.Audio.Media._ID,
          android.provider.MediaStore.Audio.Media.DISPLAY_NAME,
          android.provider.MediaStore.Audio.Media.TITLE,
          android.provider.MediaStore.Audio.Media.ARTIST,
          android.provider.MediaStore.Audio.Media.ALBUM,
          android.provider.MediaStore.Audio.Media.SIZE,
          android.provider.MediaStore.Audio.Media.DURATION,
          android.provider.MediaStore.Audio.Media.BUCKET_ID,
          android.provider.MediaStore.Audio.Media.BUCKET_DISPLAY_NAME,
          android.provider.MediaStore.Audio.Media.IS_MUSIC,
          android.provider.MediaStore.Audio.Media.IS_RINGTONE,
          android.provider.MediaStore.Audio.Media.IS_NOTIFICATION,
          android.provider.MediaStore.Audio.Media.IS_ALARM
      )
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        projectionList.add(android.provider.MediaStore.Audio.Media.RELATIVE_PATH)
      }
      val projection = projectionList.toTypedArray()

      val contentUri = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
      try {
        contentResolver.query(
            contentUri,
            projection,
            null,
            null,
            "${android.provider.MediaStore.Audio.Media.TITLE} ASC"
        )?.use { cursor ->
          val idCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media._ID)
          val nameCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.DISPLAY_NAME)
          val titleCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.TITLE)
          val artistCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.ARTIST)
          val albumCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.ALBUM)
          val sizeCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.SIZE)
          val durationCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.DURATION)
          val bucketIdCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.BUCKET_ID)
          val bucketNameCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
          val isMusicCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.IS_MUSIC)
          val isRingCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.IS_RINGTONE)
          val isNotifCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.IS_NOTIFICATION)
          val isAlarmCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.IS_ALARM)
          val relPathCol = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.RELATIVE_PATH)
          } else -1

          while (cursor.moveToNext() && jsonArray.length() < 3000) {
            val id = if (idCol != -1) cursor.getLong(idCol) else 0L
            if (id <= 0) continue

            val isMusic = if (isMusicCol != -1) cursor.getInt(isMusicCol) else 1
            val isRing = if (isRingCol != -1) cursor.getInt(isRingCol) else 0
            val isNotif = if (isNotifCol != -1) cursor.getInt(isNotifCol) else 0
            val isAlarm = if (isAlarmCol != -1) cursor.getInt(isAlarmCol) else 0
            if ((isRing != 0 || isNotif != 0 || isAlarm != 0) && isMusic == 0) continue

            val itemUri = android.content.ContentUris.withAppendedId(contentUri, id)
            val uriStr = itemUri.toString()
            if (!seenUris.add(uriStr)) continue
            seenMediaIds.add(id)

            val displayName = if (nameCol != -1) cursor.getString(nameCol) ?: "" else ""
            val title = if (titleCol != -1) cursor.getString(titleCol) ?: "" else ""
            val artist = if (artistCol != -1) cursor.getString(artistCol) ?: "" else ""
            val album = if (albumCol != -1) cursor.getString(albumCol) ?: "" else ""
            val size = if (sizeCol != -1) cursor.getLong(sizeCol) else 0L
            val durationMs = if (durationCol != -1) cursor.getLong(durationCol) else 0L
            val bucketId = if (bucketIdCol != -1) cursor.getString(bucketIdCol) ?: "" else ""
            val bucketName = (if (bucketNameCol != -1) cursor.getString(bucketNameCol) ?: "" else "").trim()
            val relPath = (if (relPathCol != -1) cursor.getString(relPathCol) ?: "" else "").trim()

            if ((size in 1..4999) || (durationMs in 1..3000)) continue
            if (displayName.isNotEmpty() && size > 0) {
              seenNameSize.add("${displayName.lowercase()}_$size")
            }

            val folderName = when {
              bucketName.isNotEmpty() && bucketName != "0" -> bucketName
              album.isNotEmpty() && album != "<unknown>" -> album
              else -> "Memória Interna"
            }
            val finalTitle = if (title.isNotEmpty() && title != "<unknown>") title else displayName.replace(Regex("\\.[^/.]+$"), "")
            val finalArtist = if (artist.isNotEmpty() && artist != "<unknown>") artist else "Arquivo Local"

            val isGenericFolder = isGenericCollectionFolder(folderName) || isGenericCollectionFolder(relPath)
            val looseFolderCover = if (!isGenericFolder) {
              folderImageCache["bucket_$bucketId"]
                  ?: folderImageCache["path_${relPath.lowercase()}"]
                  ?: folderImageCache["name_${folderName.lowercase()}"]
                  ?: (if (!isGenericCollectionFolder(album)) folderImageCache["name_${album.lowercase()}"] else null)
            } else null

            val audioCoverFallback = "https://soundwave.local/audio_cover?uri=" + java.net.URLEncoder.encode(uriStr, "UTF-8")
            val obj = org.json.JSONObject().apply {
              put("id", id)
              put("name", displayName.ifEmpty { "$finalTitle.mp3" })
              put("title", finalTitle)
              put("artist", finalArtist)
              put("album", if (album.isNotEmpty() && album != "<unknown>") album else folderName)
              put("parentFolder", folderName)
              put("uri", uriStr)
              put("coverUrl", audioCoverFallback)
              put("hasFolderCover", looseFolderCover != null)
              put("size", size)
              put("duration", Math.round(durationMs / 1000.0))
            }
            jsonArray.put(obj)
          }
        }
      } catch (e: Exception) {
        Log.w("SoundWaveMediaStore", "Error querying $contentUri: ${e.message}")
      }

      // 2. Also search MediaStore.Files for audio extensions not yet indexed in MediaStore.Audio
      try {
        val filesUri = android.provider.MediaStore.Files.getContentUri("external")
        val filesProj = mutableListOf(
            android.provider.MediaStore.Files.FileColumns._ID,
            android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME,
            android.provider.MediaStore.Files.FileColumns.TITLE,
            android.provider.MediaStore.Files.FileColumns.SIZE,
            android.provider.MediaStore.Files.FileColumns.BUCKET_ID,
            android.provider.MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME
        )
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
          filesProj.add(android.provider.MediaStore.Files.FileColumns.RELATIVE_PATH)
        }
        val selection = "${android.provider.MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'audio/%' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.mp3' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.flac' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.wav' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.m4a' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.aac' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.ogg' OR " +
            "${android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.opus'"

        contentResolver.query(filesUri, filesProj.toTypedArray(), selection, null, null)?.use { cursor ->
          val idCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns._ID)
          val nameCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME)
          val titleCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.TITLE)
          val sizeCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.SIZE)
          val bucketIdCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.BUCKET_ID)
          val bucketNameCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME)
          val relPathCol = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.RELATIVE_PATH)
          } else -1

          while (cursor.moveToNext() && jsonArray.length() < 3000) {
            val id = if (idCol != -1) cursor.getLong(idCol) else 0L
            if (id <= 0 || seenMediaIds.contains(id)) continue

            val itemUri = android.content.ContentUris.withAppendedId(filesUri, id)
            val uriStr = itemUri.toString()
            if (!seenUris.add(uriStr)) continue

            val displayName = if (nameCol != -1) cursor.getString(nameCol) ?: "" else ""
            val title = if (titleCol != -1) cursor.getString(titleCol) ?: "" else ""
            val size = if (sizeCol != -1) cursor.getLong(sizeCol) else 0L
            val bucketId = if (bucketIdCol != -1) cursor.getString(bucketIdCol) ?: "" else ""
            val bucketName = (if (bucketNameCol != -1) cursor.getString(bucketNameCol) ?: "" else "").trim()
            val relPath = (if (relPathCol != -1) cursor.getString(relPathCol) ?: "" else "").trim()

            val lowerRel = relPath.lowercase()
            if (lowerRel.startsWith("ringtones") || lowerRel.startsWith("notifications") || lowerRel.startsWith("alarms")) continue
            if (size in 1..15000) continue
            if (displayName.isNotEmpty() && size > 0 && !seenNameSize.add("${displayName.lowercase()}_$size")) continue
            seenMediaIds.add(id)

            val folderName = if (bucketName.isNotEmpty() && bucketName != "0") bucketName else "Downloads & Arquivos"
            val finalTitle = if (title.isNotEmpty() && title != "<unknown>") title else displayName.replace(Regex("\\.[^/.]+$"), "")

            val audioCoverFallback = "https://soundwave.local/audio_cover?uri=" + java.net.URLEncoder.encode(uriStr, "UTF-8")
            val obj = org.json.JSONObject().apply {
              put("id", id)
              put("name", displayName.ifEmpty { "$finalTitle.mp3" })
              put("title", finalTitle)
              put("artist", "Arquivo Local")
              put("album", folderName)
              put("parentFolder", folderName)
              put("uri", uriStr)
              put("coverUrl", audioCoverFallback)
              put("hasFolderCover", false)
              put("size", size)
              put("duration", 0)
            }
            jsonArray.put(obj)
          }
        }
      } catch (e: Exception) {
        Log.w("SoundWaveFilesStore", "Error querying files: ${e.message}")
      }

      Log.d("SoundWaveMediaStore", "Total audio tracks found: ${jsonArray.length()}")

      withContext(Dispatchers.Main) {
        if (jsonArray.length() == 0) {
          Toast.makeText(this@MainActivity, "Nenhuma música encontrada no armazenamento do celular.", Toast.LENGTH_LONG).show()
        }
        val quoted = JSONObject.quote(jsonArray.toString())
        webView?.evaluateJavascript(
            "if (window.onNativeFolderScanned) { window.onNativeFolderScanned($quoted, $isSyncMode); }",
            null)
      }
    }
  }

  private val audioFilePickerLauncher: ActivityResultLauncher<Intent> =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
          val data = result.data ?: return@registerForActivityResult
          val selectedUris = mutableListOf<Uri>()
          val clipData = data.clipData
          if (clipData != null) {
            for (i in 0 until clipData.itemCount) {
              selectedUris.add(clipData.getItemAt(i).uri)
            }
          } else if (data.data != null) {
            selectedUris.add(data.data!!)
          }

          if (selectedUris.isEmpty()) return@registerForActivityResult

          lifecycleScope.launch(Dispatchers.IO) {
            val jsonArray = org.json.JSONArray()
            val audioItems = mutableListOf<Triple<Uri, String, Long>>()
            val imageMap = mutableMapOf<String, String>() // name to uriStr

            for (uri in selectedUris) {
              try {
                try {
                  contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}

                var name = ""
                var size = 0L
                var mime = contentResolver.getType(uri) ?: ""

                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                  if (cursor.moveToFirst()) {
                    val nIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (nIdx != -1) name = cursor.getString(nIdx) ?: ""
                    if (sIdx != -1) size = cursor.getLong(sIdx)
                  }
                }
                if (name.isEmpty()) name = uri.lastPathSegment ?: "file"

                if (mime.startsWith("audio/") || name.matches(Regex(".*\\.(mp3|flac|wav|m4a|aac|ogg|opus)$", RegexOption.IGNORE_CASE))) {
                  audioItems.add(Triple(uri, name, size))
                } else if (mime.startsWith("image/") || name.matches(Regex(".*\\.(jpg|jpeg|png|webp|bmp|gif|jfif|heic)$", RegexOption.IGNORE_CASE))) {
                  imageMap[name.lowercase()] = uri.toString()
                }
              } catch (_: Exception) {}
            }

            // Melhor capa do lote
            var batchCoverUrl: String? = null
            if (imageMap.isNotEmpty()) {
              val bestKey = imageMap.keys.find {
                it.contains("cover") || it.contains("folder") || it.contains("album") ||
                    it.contains("front") || it.contains("capa") || it.contains("art")
              } ?: imageMap.keys.first()
              val coverUri = imageMap[bestKey]!!
              batchCoverUrl = "https://soundwave.local/cover?uri=" + java.net.URLEncoder.encode(coverUri, "UTF-8")
            }

            for ((uri, displayName, fileSize) in audioItems) {
              try {
                var title = ""
                var artist = ""
                var album = ""
                var durationSec = 0L

                val mmr = android.media.MediaMetadataRetriever()
                try {
                  mmr.setDataSource(applicationContext, uri)
                  title = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE) ?: ""
                  artist = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
                  album = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
                  val durStr = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                  if (!durStr.isNullOrEmpty()) {
                    durationSec = Math.round(durStr.toLong() / 1000.0)
                  }
                } catch (_: Exception) {
                } finally {
                  try { mmr.release() } catch (_: Exception) {}
                }

                val finalTitle = title.ifEmpty { displayName.replace(Regex("\\.[^/.]+$"), "") }
                val finalArtist = artist.ifEmpty { "Arquivo Local" }
                val finalFolder = album.ifEmpty { "Arquivos Selecionados" }
                val rawBase = displayName.replace(Regex("\\.[^/.]+$"), "").lowercase()
                val matchedImgUri = imageMap.entries.find { (k, _) ->
                  k.replace(Regex("\\.[^/.]+$"), "") == rawBase
                }?.value
                val specificBatchCover = if (matchedImgUri != null) {
                  "https://soundwave.local/cover?uri=" + java.net.URLEncoder.encode(matchedImgUri, "UTF-8")
                } else if (!isGenericCollectionFolder(finalFolder) && batchCoverUrl != null) {
                  batchCoverUrl
                } else null
                val audioCoverFallback = "https://soundwave.local/audio_cover?uri=" + java.net.URLEncoder.encode(uri.toString(), "UTF-8")

                val obj = org.json.JSONObject().apply {
                  put("id", Math.abs(uri.toString().hashCode()))
                  put("name", displayName)
                  put("title", finalTitle)
                  put("artist", finalArtist)
                  put("album", finalFolder)
                  put("parentFolder", finalFolder)
                  put("uri", uri.toString())
                  put("coverUrl", specificBatchCover ?: audioCoverFallback)
                  put("hasFolderCover", specificBatchCover != null)
                  put("size", fileSize)
                  put("duration", durationSec)
                }
                jsonArray.put(obj)
              } catch (e: Exception) {
                Log.w("SoundWaveFilePicker", "Error processing uri $uri: ${e.message}")
              }
            }

            withContext(Dispatchers.Main) {
              if (jsonArray.length() > 0) {
                val quoted = JSONObject.quote(jsonArray.toString())
                webView?.evaluateJavascript(
                    "if (window.onNativeFolderScanned) { window.onNativeFolderScanned($quoted, false); }",
                    null)
              } else {
                Toast.makeText(this@MainActivity, "Nenhum arquivo de áudio pôde ser adicionado.", Toast.LENGTH_SHORT).show()
              }
            }
          }
        }
      }

  private val fileChooserLauncher: ActivityResultLauncher<Intent> =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (filePathCallback != null) {
          val results: Array<Uri>? =
              if (result.resultCode == RESULT_OK) {
                val data = result.data
                if (data != null) {
                  val clipData = data.clipData
                  if (clipData != null) {
                    val count = clipData.itemCount
                    val uris = mutableListOf<Uri>()
                    for (i in 0 until count) {
                      val u = clipData.getItemAt(i).uri
                      try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                      uris.add(u)
                    }
                    uris.toTypedArray()
                  } else if (data.data != null) {
                    val u = data.data!!
                    try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                    arrayOf(u)
                  } else null
                } else null
              } else null

          filePathCallback?.onReceiveValue(results)
          filePathCallback = null
        }
      }

  private val folderChooserLauncher: ActivityResultLauncher<Intent> =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
          val treeUri: Uri = result.data?.data ?: return@registerForActivityResult
          try {
            contentResolver.takePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("last_folder_uri", treeUri.toString())
                .remove("last_native_folder_path")
                .apply()
          } catch (_: Exception) {}

          lifecycleScope.launch(Dispatchers.IO) {
            val jsonArray = scanFolderTree(treeUri)
            withContext(Dispatchers.Main) {
              if (jsonArray.length() == 0) {
                Toast.makeText(
                        this@MainActivity,
                        "Nenhuma música encontrada na pasta selecionada.",
                        Toast.LENGTH_LONG)
                    .show()
              }
              val quoted = JSONObject.quote(jsonArray.toString())
              webView?.evaluateJavascript(
                  "if (window.onNativeFolderScanned) { window.onNativeFolderScanned($quoted, false, true); }",
                  null)
            }
          }
        }
      }

  private fun scanFolderTree(treeUri: Uri): org.json.JSONArray {
    val jsonArray = org.json.JSONArray()
    try {
      val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
      var rootName = ""
      try {
        val decoded = Uri.decode(treeUri.toString())
        if (decoded.contains(":")) rootName = decoded.substringAfterLast(":")
      } catch (_: Exception) {}
      scanDirRecursive(treeUri, docId, rootName, jsonArray, null)
    } catch (e: Exception) {
      Log.w("SoundWaveFolderScanner", "Error scanning folder tree: ${e.message}")
    }
    return jsonArray
  }

  private fun findFirstCoverInSubdirs(
      treeUri: Uri,
      subdirs: List<Pair<String, String>>
  ): String? {
    // Se a pasta tiver subpasta como "Artwork", "Covers", "Capas", "Scans" ou similar, busca imagem lá dentro
    val artSubdirs = subdirs.sortedByDescending { (_, name) ->
      val n = name.lowercase()
      if (n.contains("cover") || n.contains("art") || n.contains("capa") || n.contains("scan") || n.contains("image") || n.contains("img")) 1 else 0
    }
    for ((subId, _) in artSubdirs) {
      try {
        val subChildrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, subId)
        val proj = arrayOf(
            android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        contentResolver.query(subChildrenUri, proj, null, null, null)?.use { c ->
          val idIdx = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
          val nameIdx = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
          val mimeIdx = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
          val foundImages = mutableListOf<Pair<String, String>>()
          while (c.moveToNext()) {
            val cid = c.getString(idIdx) ?: continue
            val cname = c.getString(nameIdx) ?: continue
            val cmime = c.getString(mimeIdx) ?: ""
            if (cmime.startsWith("image/") || cname.matches(Regex(".*\\.(jpg|jpeg|png|webp|bmp|gif|jfif|heic)$", RegexOption.IGNORE_CASE))) {
              foundImages.add(cid to cname)
            }
          }
          if (foundImages.isNotEmpty()) {
            val best = foundImages.find { (_, name) ->
              val n = name.lowercase()
              n.contains("cover") || n.contains("folder") || n.contains("album") || n.contains("front") || n.contains("capa") || n.contains("art")
            } ?: foundImages.first()
            val coverDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, best.first)
            return "https://soundwave.local/cover?uri=" + java.net.URLEncoder.encode(coverDocUri.toString(), "UTF-8")
          }
        }
      } catch (_: Exception) {}
    }
    return null
  }

  private fun scanDirRecursive(
      treeUri: Uri,
      parentDocId: String,
      currentPath: String,
      jsonArray: org.json.JSONArray,
      inheritedCoverUrl: String? = null
  ) {
    if (jsonArray.length() >= 2000) return
    val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
    val projection = arrayOf(
        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
        android.provider.DocumentsContract.Document.COLUMN_SIZE
    )

    try {
      contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
        val idIndex = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIndex = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIndex = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeIndex = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_SIZE)

        val audioItems = mutableListOf<Triple<String, String, Long>>()
        val subdirs = mutableListOf<Pair<String, String>>()
        val imageItems = mutableListOf<Pair<String, String>>()

        while (cursor.moveToNext()) {
          val childId = cursor.getString(idIndex) ?: continue
          val displayName = cursor.getString(nameIndex) ?: continue
          val mimeType = cursor.getString(mimeIndex) ?: ""
          val size = if (sizeIndex != -1) cursor.getLong(sizeIndex) else 0L

          if (mimeType == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
            subdirs.add(childId to displayName)
          } else if (mimeType.startsWith("audio/") || displayName.matches(Regex(".*\\.(mp3|flac|wav|m4a|aac|ogg|wma|opus|3gp|mp4)$", RegexOption.IGNORE_CASE))) {
            if (jsonArray.length() + audioItems.size < 2000) {
              audioItems.add(Triple(childId, displayName, size))
            }
          } else if (mimeType.startsWith("image/") || displayName.matches(Regex(".*\\.(jpg|jpeg|png|webp|bmp|gif|jfif|heic)$", RegexOption.IGNORE_CASE))) {
            imageItems.add(childId to displayName)
          }
        }

        val rawFolderName = if (currentPath.contains("/")) currentPath.substringAfterLast("/").trim() else (if (currentPath.isNotEmpty()) currentPath.trim() else "Pasta Selecionada")
        val parentFolder = rawFolderName.ifEmpty { "Pasta Selecionada" }
        val isGenericFolder = isGenericCollectionFolder(parentFolder)

        // 1. Localiza a melhor capa solta dentro da própria pasta (apenas se NÃO for pasta genérica de downloads/coleção)
        var folderCoverUrl: String? = null
        if (!isGenericFolder && imageItems.isNotEmpty()) {
          val bestImage = imageItems.find { (_, name) ->
            val n = name.lowercase()
            n.contains("cover") || n.contains("folder") || n.contains("album") ||
                n.contains("front") || n.contains("capa") || n.contains("art") || n.contains("thumb")
          }
          if (bestImage != null) {
            val coverDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, bestImage.first)
            folderCoverUrl = "https://soundwave.local/cover?uri=" + java.net.URLEncoder.encode(coverDocUri.toString(), "UTF-8")
          }
        }

        // 2. Se não houver imagem solta na pasta atual, verifica subpastas de capa (Artwork/Covers) ou herda da pasta pai (ex: CD1/CD2)
        if (!isGenericFolder && folderCoverUrl == null && audioItems.isNotEmpty() && subdirs.isNotEmpty()) {
          folderCoverUrl = findFirstCoverInSubdirs(treeUri, subdirs)
        }
        if (!isGenericFolder && folderCoverUrl == null) {
          folderCoverUrl = inheritedCoverUrl
        }

        var artistName = "Arquivo Local"
        var albumName = parentFolder
        if (parentFolder.contains(" - ")) {
          artistName = parentFolder.substringBefore(" - ").trim()
          albumName = parentFolder.substringAfter(" - ").trim()
        } else if (currentPath.contains(" / ")) {
          val parts = currentPath.split(" / ").map { it.trim() }.filter { it.isNotEmpty() }
          if (parts.size >= 2) {
            artistName = parts[parts.size - 2]
            albumName = parts.last()
          }
        }

        for ((childId, displayName, size) in audioItems) {
          val docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
          val trackTitle = displayName.replace(Regex("\\.[^/.]+$"), "")
          // Tenta usar imagem específica com mesmo nome da faixa se existir, senão prioriza embedded/audio_cover
          val matchingTrackImage = imageItems.find { (_, imgName) ->
            imgName.replace(Regex("\\.[^/.]+$"), "").equals(trackTitle, ignoreCase = true)
          }
          val specificTrackCoverUrl = if (matchingTrackImage != null) {
            val trkImgUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, matchingTrackImage.first)
            "https://soundwave.local/cover?uri=" + java.net.URLEncoder.encode(trkImgUri.toString(), "UTF-8")
          } else null

          val audioCoverFallback = "https://soundwave.local/audio_cover?uri=" + java.net.URLEncoder.encode(docUri.toString(), "UTF-8")

          val obj = org.json.JSONObject().apply {
            put("id", Math.abs(docUri.toString().hashCode()))
            put("name", displayName)
            put("title", trackTitle)
            put("artist", artistName)
            put("album", albumName)
            put("parentFolder", parentFolder)
            put("relPath", if (currentPath.isEmpty()) displayName else "$currentPath / $displayName")
            put("uri", docUri.toString())
            put("coverUrl", specificTrackCoverUrl ?: audioCoverFallback)
            put("hasFolderCover", (specificTrackCoverUrl != null || (!isGenericFolder && folderCoverUrl != null)))
            put("size", size)
          }
          jsonArray.put(obj)
        }

        val childInheritedCover = if (isGenericFolder) null else folderCoverUrl
        for ((subId, subName) in subdirs) {
          val nextPath = if (currentPath.isEmpty()) subName else "$currentPath / $subName"
          scanDirRecursive(treeUri, subId, nextPath, jsonArray, childInheritedCover)
        }
      }
    } catch (e: Exception) {
      Log.w("SoundWaveFolderScanner", "Error querying children for $parentDocId: ${e.message}")
    }
  }

  private fun monitorDownloadProgress(downloadId: Long, fileName: String, manager: DownloadManager) {
    lifecycleScope.launch(Dispatchers.IO) {
      var isDownloading = true
      var lastReportedPercent = -1

      while (isDownloading && isActive) {
        try {
          val query = DownloadManager.Query().setFilterById(downloadId)
          val cursor = manager.query(query)
          if (cursor != null && cursor.moveToFirst()) {
            val bytesCol = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val totalCol = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            val statusCol = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val reasonCol = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)

            val bytesDownloaded = if (bytesCol != -1) cursor.getLong(bytesCol) else 0L
            val totalBytes = if (totalCol != -1) cursor.getLong(totalCol) else 0L
            val status = if (statusCol != -1) cursor.getInt(statusCol) else -1
            val reason = if (reasonCol != -1) cursor.getInt(reasonCol) else 0

            cursor.close()

            when (status) {
              DownloadManager.STATUS_RUNNING -> {
                if (totalBytes > 0) {
                  val percent = ((bytesDownloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                  if (percent != lastReportedPercent && (percent - lastReportedPercent >= 10 || percent == 100)) {
                    lastReportedPercent = percent
                    withContext(Dispatchers.Main) {
                      val qName = JSONObject.quote(fileName)
                      webView?.evaluateJavascript(
                          "if (window.onNativeDownloadProgress) { window.onNativeDownloadProgress($downloadId, $qName, $percent); }",
                          null
                      )
                    }
                  }
                }
              }
              DownloadManager.STATUS_SUCCESSFUL -> {
                isDownloading = false
                withContext(Dispatchers.Main) {
                  val qName = JSONObject.quote(fileName)
                  Toast.makeText(this@MainActivity, "✅ Download concluído: $fileName (em Download/SoundWave)", Toast.LENGTH_SHORT).show()
                  webView?.evaluateJavascript(
                      "if (window.onNativeDownloadComplete) { window.onNativeDownloadComplete($downloadId, $qName); }",
                      null
                  )
                }
              }
              DownloadManager.STATUS_FAILED -> {
                isDownloading = false
                withContext(Dispatchers.Main) {
                  val qName = JSONObject.quote(fileName)
                  val errMsg = "Falha no download (código $reason)"
                  val qErr = JSONObject.quote(errMsg)
                  Toast.makeText(this@MainActivity, "❌ $errMsg: $fileName", Toast.LENGTH_LONG).show()
                  webView?.evaluateJavascript(
                      "if (window.onNativeDownloadError) { window.onNativeDownloadError($downloadId, $qName, $qErr); }",
                      null
                  )
                }
              }
            }
          } else {
            cursor?.close()
            isDownloading = false
          }
        } catch (e: Exception) {
          Log.w("SoundWaveDownload", "Error querying download progress: ${e.message}")
          isDownloading = false
        }
        delay(1200)
      }
    }
  }

  inner class AndroidTorrentBridge {

    @JavascriptInterface
    fun isAndroidTv(): Boolean {
      return isAndroidTvDevice()
    }

    @JavascriptInterface
    fun getEqualizerPresets(): String {
      val arr = org.json.JSONArray()
      try {
        ensureEqualizerPrefsLoaded()
        val eq = ensureEqualizer()
        if (eq != null && eq.numberOfPresets > 0) {
          val numPresets = eq.numberOfPresets
          for (i in 0 until numPresets) {
            val name = try { eq.getPresetName(i.toShort()) } catch (_: Exception) { null }
            val obj = org.json.JSONObject().apply {
              put("id", i)
              put("name", name ?: "Preset $i")
            }
            arr.put(obj)
          }
        } else {
          val fallbackPresets = listOf(
              "Normal", "Pop", "Rock", "Jazz", "Clássico", "Bass Boost", "Vocal", "Eletrônica"
          )
          fallbackPresets.forEachIndexed { i, name ->
            arr.put(org.json.JSONObject().apply {
              put("id", i)
              put("name", name)
            })
          }
        }
      } catch (_: Exception) {}
      return arr.toString()
    }

    @JavascriptInterface
    fun getEqualizerPresetId(): Int {
      ensureEqualizerPrefsLoaded()
      return savedEqPreset
    }

    @JavascriptInterface
    fun getEqualizerStatus(): String {
      val obj = org.json.JSONObject()
      try {
        ensureEqualizerPrefsLoaded()
        val eq = ensureEqualizer()
        val hasMediaPlayer = mediaPlayer != null && isNativePrepared
        val sessionId = audioEqualizerSessionId
        obj.put("enabled", isEqEnabledPref)
        obj.put("presetId", savedEqPreset)
        obj.put("attached", eq != null)
        obj.put("sessionId", sessionId)
        obj.put("isGlobalMix", sessionId == 0)
        obj.put("nativeActive", hasMediaPlayer)
        obj.put("numBands", eq?.numberOfBands?.toInt() ?: 5)
        obj.put("hasBassBoost", audioBassBoost != null)
        obj.put("bassStrength", savedBassStrength)
      } catch (_: Exception) {}
      return obj.toString()
    }

    @JavascriptInterface
    fun setEqualizerPreset(presetIndex: Int): Boolean {
      synchronized(eqLock) {
        return try {
          ensureEqualizerPrefsLoaded()
          savedEqPreset = presetIndex
          // Auto-enable when user explicitly selects a preset
          isEqEnabledPref = true

          val eq = ensureEqualizer()
          val presetName = if (eq != null && presetIndex in 0 until eq.numberOfPresets) {
            try { eq.getPresetName(presetIndex.toShort()) ?: "" } catch (_: Exception) { "" }
          } else {
            val fallbackNames = listOf("Normal", "Pop", "Rock", "Jazz", "Clássico", "Bass Boost", "Vocal", "Eletrônica")
            fallbackNames.getOrNull(presetIndex) ?: ""
          }
          val isFlatPreset = presetName.contains("normal", true) || presetName.contains("flat", true) || presetIndex == 0 && presetName.isEmpty()

          savedBandLevels.clear()

          val bassStrength = resolveBassStrengthForPreset(presetName, presetIndex)
          savedBassStrength = bassStrength

          if (eq != null) {
            val numBands = eq.numberOfBands.toInt()
            val range = try { eq.bandLevelRange } catch (_: Exception) { null }
            val minL = if (range != null && range.isNotEmpty()) range[0].toInt() else -1500
            val maxL = if (range != null && range.size > 1) range[1].toInt() else 1500

            var usePresetWorked = false
            var maxAbsHardware = 0
            if (presetIndex in 0 until eq.numberOfPresets) {
              try {
                eq.usePreset(presetIndex.toShort())
                for (i in 0 until numBands) {
                  val lvl = eq.getBandLevel(i.toShort()).toInt()
                  val absLvl = kotlin.math.abs(lvl)
                  if (absLvl > maxAbsHardware) maxAbsHardware = absLvl
                }
                usePresetWorked = true
              } catch (pe: Exception) {
                Log.w("SoundWave", "eq.usePreset($presetIndex) failed: ${pe.message}")
              }
            }

            // If hardware preset is missing or too subtle/flat for a colored mode, apply clear tuned curve
            val customCurve = resolveCurveForPreset(presetName, presetIndex, numBands, minL, maxL)
            val shouldApplyCustomCurve = !usePresetWorked || (!isFlatPreset && maxAbsHardware < 400) || (isFlatPreset && maxAbsHardware > 50)

            if (shouldApplyCustomCurve) {
              for (i in 0 until numBands) {
                val lvl = customCurve.getOrElse(i) { 0 }.coerceIn(minL, maxL)
                try {
                  eq.setBandLevel(i.toShort(), lvl.toShort())
                } catch (_: Exception) {}
                savedBandLevels[i] = lvl
              }
            } else {
              for (i in 0 until numBands) {
                val lvl = try { eq.getBandLevel(i.toShort()).toInt() } catch (_: Exception) { customCurve.getOrElse(i) { 0 } }
                savedBandLevels[i] = lvl
              }
            }

            try { eq.enabled = true } catch (_: Exception) {}
            applyBassBoostState(bassStrength, true)
          } else {
            val fallbackCurve = resolveCurveForPreset(presetName, presetIndex, 5, -1500, 1500)
            fallbackCurve.forEachIndexed { b, lvl ->
              savedBandLevels[b] = lvl
            }
          }

          persistEqualizerPrefs()
          eq != null
        } catch (e: Exception) {
          Log.w("SoundWave", "Error setting preset: ${e.message}")
          false
        }
      }
    }

    @JavascriptInterface
    fun getEqualizerBands(): String {
      val arr = org.json.JSONArray()
      synchronized(eqLock) {
        try {
          ensureEqualizerPrefsLoaded()
          val eq = ensureEqualizer()
          if (eq != null && eq.numberOfBands > 0) {
            val numBands = eq.numberOfBands.toInt()
            val range = try { eq.bandLevelRange } catch (_: Exception) { null }
            val minL = if (range != null && range.isNotEmpty()) range[0].toInt() else -1500
            val maxL = if (range != null && range.size > 1) range[1].toInt() else 1500
            for (i in 0 until numBands) {
              val centerFreq = try { eq.getCenterFreq(i.toShort()) / 1000 } catch (_: Exception) { 0 }
              val currentLevel = savedBandLevels[i] ?: try { eq.getBandLevel(i.toShort()).toInt() } catch (_: Exception) { 0 }
              val obj = org.json.JSONObject().apply {
                put("band", i)
                put("frequency", if (centerFreq >= 1000) "${centerFreq / 1000}kHz" else "${centerFreq}Hz")
                put("minLevel", minL)
                put("maxLevel", maxL)
                put("level", currentLevel.coerceIn(minL, maxL))
              }
              arr.put(obj)
            }
          } else {
            val defaultBands = listOf(
                Triple(0, "60Hz", savedBandLevels[0] ?: 0),
                Triple(1, "230Hz", savedBandLevels[1] ?: 0),
                Triple(2, "910Hz", savedBandLevels[2] ?: 0),
                Triple(3, "3.6kHz", savedBandLevels[3] ?: 0),
                Triple(4, "14kHz", savedBandLevels[4] ?: 0)
            )
            for ((band, freq, lvl) in defaultBands) {
              arr.put(org.json.JSONObject().apply {
                put("band", band)
                put("frequency", freq)
                put("minLevel", -1500)
                put("maxLevel", 1500)
                put("level", lvl)
              })
            }
          }
        } catch (_: Exception) {}
      }
      return arr.toString()
    }

    @JavascriptInterface
    fun setEqualizerBandLevel(bandIndex: Int, levelMillibels: Int) {
      synchronized(eqLock) {
        try {
          ensureEqualizerPrefsLoaded()
          val eq = ensureEqualizer()
          val range = try { eq?.bandLevelRange } catch (_: Exception) { null }
          val minL = if (range != null && range.isNotEmpty()) range[0].toInt() else -1500
          val maxL = if (range != null && range.size > 1) range[1].toInt() else 1500
          val clamped = levelMillibels.coerceIn(minL, maxL)

          savedEqPreset = -1 // Manual / Custom curve
          savedBandLevels[bandIndex] = clamped
          isEqEnabledPref = true

          if (eq != null) {
            try {
              eq.enabled = true
              if (bandIndex in 0 until eq.numberOfBands) {
                eq.setBandLevel(bandIndex.toShort(), clamped.toShort())
              }
            } catch (e: Exception) {
              Log.w("SoundWave", "Error calling eq.setBandLevel: ${e.message}")
            }
          }

          if (bandIndex == 0) {
            val bassTarget = if (clamped > 200) ((clamped - 200) * 650 / 1300).coerceIn(0, 750) else 0
            savedBassStrength = bassTarget
            applyBassBoostState(bassTarget, true)
          }

          persistEqualizerPrefs()
        } catch (e: Exception) {
          Log.w("SoundWave", "Error setting band level: ${e.message}")
        }
      }
    }

    @JavascriptInterface
    fun setEqualizerEnabled(enabled: Boolean): Boolean {
      synchronized(eqLock) {
        return try {
          ensureEqualizerPrefsLoaded()
          isEqEnabledPref = enabled
          val eq = ensureEqualizer()
          if (eq != null) {
            try { eq.enabled = enabled } catch (_: Exception) {}
            if (enabled) {
              applySavedEqualizerSettings(eq)
            }
          }
          applyBassBoostState(if (enabled) savedBassStrength else 0, enabled)
          persistEqualizerPrefs()
          isEqEnabledPref
        } catch (_: Exception) {
          false
        }
      }
    }

    @JavascriptInterface
    fun isEqualizerEnabled(): Boolean {
      ensureEqualizerPrefsLoaded()
      return isEqEnabledPref
    }

    @JavascriptInterface
    fun isTvModeActive(): Boolean {
      val active = resolveEffectiveTvMode()
      tvModeActive = active
      return active
    }

    @JavascriptInterface
    fun getTvModePreference(): String {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      return prefs.getString("tv_mode_pref", "auto") ?: "auto"
    }

    @JavascriptInterface
    fun setTvModePreference(mode: String): Boolean {
      val clean = when (mode.lowercase()) {
        "tv", "mobile" -> mode.lowercase()
        else -> "auto"
      }
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .edit()
          .putString("tv_mode_pref", clean)
          .apply()
      val active = resolveEffectiveTvMode()
      tvModeActive = active
      return active
    }

    @JavascriptInterface
    fun setTvEditingText(editing: Boolean) {
      tvEditingTextInput = editing
    }

    @JavascriptInterface
    fun setWebAudioBackgroundRequired(required: Boolean) {
      webAudioKeepAliveRequired = required
    }

    @JavascriptInterface
    fun isLowPowerSafeMode(): Boolean {
      return lowPowerSafeModeActive
    }

    @JavascriptInterface
    fun setVideoFullscreenMode(enabled: Boolean) {
      runOnUiThread {
        try {
          isVideoImmersiveFullscreen = enabled
          val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
          insetsController.systemBarsBehavior =
              androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
          if (enabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
              val attrs = window.attributes
              attrs.layoutInDisplayCutoutMode =
                  android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
              window.attributes = attrs
            }
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            container.setPadding(0, 0, 0, 0)
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            container.postDelayed({
              if (isVideoImmersiveFullscreen) {
                container.setPadding(0, 0, 0, 0)
                insetsController.hide(WindowInsetsCompat.Type.systemBars())
                ViewCompat.requestApplyInsets(container)
              }
            }, 180)
          } else {
            hideCustomVideoView()
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
              val attrs = window.attributes
              attrs.layoutInDisplayCutoutMode =
                  android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
              window.attributes = attrs
            }
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ViewCompat.requestApplyInsets(container)
          }
        } catch (_: Exception) {}
      }
    }

    @JavascriptInterface
    fun hasAudioStoragePermission(): Boolean {
      return hasAudioStoragePermissionInternal()
    }

    @JavascriptInterface
    fun listNativeStorageFolders(requestedPath: String): String {
      val result = org.json.JSONObject()
      val rootsArray = org.json.JSONArray()
      val foldersArray = org.json.JSONArray()
      val audioRegex = Regex(".*\\.(mp3|flac|wav|m4a|aac|ogg|wma|opus|3gp|mp4)$", RegexOption.IGNORE_CASE)

      try {
        val cleanReq = requestedPath.trim()
        val internalRoot = File("/storage/emulated/0")
        if (cleanReq.isEmpty() || cleanReq == "__ROOT__") {
          if (internalRoot.exists() && internalRoot.canRead()) {
            rootsArray.put(org.json.JSONObject().apply {
              put("name", "Memória Interna")
              put("path", internalRoot.absolutePath)
              put("isUsb", false)
            })
            listOf("Music", "Download", "Downloads").forEach { quick ->
              val qf = File(internalRoot, quick)
              if (qf.exists() && qf.isDirectory && qf.canRead()) {
                rootsArray.put(org.json.JSONObject().apply {
                  put("name", "Pasta $quick")
                  put("path", qf.absolutePath)
                  put("isUsb", false)
                })
              }
            }
          }
          val storageDir = File("/storage")
          storageDir.listFiles()?.forEach { vol ->
            val vName = vol.name
            if (vol.isDirectory && vName != "emulated" && vName != "self" && !vName.startsWith(".") && vol.canRead()) {
              rootsArray.put(org.json.JSONObject().apply {
                put("name", "USB / SD ($vName)")
                put("path", vol.absolutePath)
                put("isUsb", true)
              })
            }
          }
          result.put("mode", "roots")
          result.put("currentPath", "__ROOT__")
          result.put("parentPath", "")
          result.put("audioCountHere", 0)
          result.put("roots", rootsArray)
          result.put("folders", foldersArray)
        } else {
          val dir = File(cleanReq)
          val children = if (dir.exists() && dir.isDirectory && dir.canRead()) dir.listFiles() else null
          var audioCountHere = 0
          val subDirs = mutableListOf<File>()
          children?.forEach { child ->
            val n = child.name
            if (n.startsWith(".")) return@forEach
            if (child.isDirectory) {
              if (!n.equals("Android", true) && child.canRead()) {
                subDirs.add(child)
              }
            } else if (child.isFile && audioRegex.matches(n)) {
              audioCountHere++
            }
          }
          subDirs.sortBy { it.name.lowercase() }
          for (sub in subDirs) {
            var directAudios = 0
            try {
              sub.listFiles()?.forEach { f ->
                if (f.isFile && audioRegex.matches(f.name)) directAudios++
              }
            } catch (_: Exception) {}
            foldersArray.put(org.json.JSONObject().apply {
              put("name", sub.name)
              put("path", sub.absolutePath)
              put("audioCount", directAudios)
            })
          }
          val parent = dir.parentFile
          val parentPath = if (cleanReq == "/storage/emulated/0" || parent == null || parent.absolutePath == "/storage" || parent.absolutePath == "/") {
            "__ROOT__"
          } else {
            parent.absolutePath
          }
          result.put("mode", "dir")
          result.put("currentPath", dir.absolutePath)
          result.put("currentName", if (dir.absolutePath == "/storage/emulated/0") "Memória Interna" else dir.name)
          result.put("parentPath", parentPath)
          result.put("audioCountHere", audioCountHere)
          result.put("roots", rootsArray)
          result.put("folders", foldersArray)
        }
      } catch (e: Exception) {
        result.put("error", e.message ?: "Erro ao listar pastas")
      }
      return result.toString()
    }

    @JavascriptInterface
    fun scanNativeDirectoryPath(dirPath: String): Boolean {
      val clean = dirPath.trim()
      if (clean.isEmpty() || clean == "__ROOT__") return false
      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          .edit()
          .putString("last_native_folder_path", clean)
          .remove("last_folder_uri")
          .apply()
      scanDirectoryFilesInternal(clean, false)
      return true
    }

    @JavascriptInterface
    fun getNetworkType(): String {
      return this@MainActivity.getNetworkType()
    }

    @JavascriptInterface
    fun scanDeviceMediaStore() {
      runOnUiThread {
        requestStoragePermissionsAndScan(false)
      }
    }

    @JavascriptInterface
    fun scanDeviceFolder() {
      runOnUiThread {
        try {
          val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
          }
          folderChooserLauncher.launch(intent)
        } catch (e: Exception) {
          Toast.makeText(
                  this@MainActivity,
                  "Não foi possível abrir o seletor de pastas.",
                  Toast.LENGTH_SHORT)
              .show()
          webView?.evaluateJavascript(
              "if (window.onNativeFolderScanCanceled) { window.onNativeFolderScanCanceled(); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun requestAudioPermissionOnly() {
      runOnUiThread {
        requestAudioPermissionOnlyInternal()
      }
    }

    @JavascriptInterface
    fun hasSelectedFolder(): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      val nativeDir = prefs.getString("last_native_folder_path", "") ?: ""
      if (nativeDir.isNotEmpty() && File(nativeDir).exists()) return true
      val saved = prefs.getString("last_folder_uri", "") ?: ""
      return saved.isNotEmpty()
    }

    @JavascriptInterface
    fun pickAudioFiles() {
      runOnUiThread {
        try {
          val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "audio/*",
                    "application/ogg",
                    "application/x-ogg",
                    "application/octet-stream"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
          }
          audioFilePickerLauncher.launch(intent)
        } catch (e: Exception) {
          try {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
              type = "audio/*"
              putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
              addCategory(Intent.CATEGORY_OPENABLE)
            }
            audioFilePickerLauncher.launch(fallback)
          } catch (e2: Exception) {
            Toast.makeText(this@MainActivity, "Erro ao abrir seletor: ${e2.message}", Toast.LENGTH_SHORT).show()
          }
        }
      }
    }

    @JavascriptInterface
    fun syncLastFolder(): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      val nativeDir = prefs.getString("last_native_folder_path", null)
      if (!nativeDir.isNullOrEmpty() && File(nativeDir).exists()) {
        scanDirectoryFilesInternal(nativeDir, true)
        return true
      }

      val savedUriStr = prefs.getString("last_folder_uri", null)
      if (savedUriStr.isNullOrEmpty()) {
        runOnUiThread {
          webView?.evaluateJavascript(
              "if (window.onNativeFolderScanCanceled) { window.onNativeFolderScanCanceled(); }",
              null)
        }
        return false
      }

      val treeUri = Uri.parse(savedUriStr)
      lifecycleScope.launch(Dispatchers.IO) {
        val jsonArray = scanFolderTree(treeUri)
        withContext(Dispatchers.Main) {
          if (jsonArray.length() == 0) {
            Toast.makeText(
                    this@MainActivity,
                    "Nenhuma música encontrada na pasta selecionada.",
                    Toast.LENGTH_SHORT)
                .show()
          }
          val quoted = JSONObject.quote(jsonArray.toString())
          webView?.evaluateJavascript(
              "if (window.onNativeFolderScanned) { window.onNativeFolderScanned($quoted, true, true); }",
              null)
        }
      }
      return true
    }

    @JavascriptInterface
    fun getLastFolderUri(): String {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      val nativeDir = prefs.getString("last_native_folder_path", "") ?: ""
      if (nativeDir.isNotEmpty()) {
        return File(nativeDir).name.ifEmpty { nativeDir }
      }
      val saved = prefs.getString("last_folder_uri", "") ?: ""
      if (saved.isEmpty()) return ""
      return try {
        val decoded = Uri.decode(saved)
        if (decoded.contains(":")) decoded.substringAfterLast(":") else decoded
      } catch (_: Exception) {
        ""
      }
    }

    @JavascriptInterface
    fun clearLastFolder() {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      prefs.edit().remove("last_native_folder_path").remove("last_folder_uri").apply()
      runOnUiThread {
        webView?.evaluateJavascript("if (typeof window.onFolderCleared === 'function') { window.onFolderCleared(); }", null)
      }
    }

    /**
     * Non-blocking asynchronous search. Fetches data on Dispatchers.IO and posts back to JavaScript
     * via evaluateJavascript to avoid freezing the Chromium renderer/IPC thread.
     */
    @JavascriptInterface
    fun searchRealTorrentsAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val result =
            try {
              val encoded = URLEncoder.encode(query.trim(), "UTF-8")
              val url = "https://apibay.org/q.php?q=$encoded&cat=100"
              val request =
                  Request.Builder()
                      .url(url)
                      .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/1.0")
                      .header("Accept", "application/json")
                      .build()
              val response = okHttpClient.newCall(request).execute()
              response.body?.string() ?: "[]"
            } catch (e: Exception) {
              Log.w("SoundWaveBridge", "Async search error: ${e.message}")
              "[]"
            }

        withContext(Dispatchers.Main) {
          val quoted = JSONObject.quote(result)
          webView?.evaluateJavascript(
              "if (window.onRealTorrentsLoaded) { window.onRealTorrentsLoaded('$callbackId', $quoted); }",
              null)
        }
      }
    }

    private fun normalizeCoverText(raw: String?): String {
      if (raw.isNullOrBlank()) return ""
      val noExt = raw.replace(Regex("\\.(mp3|flac|wav|m4a|aac|ogg|wma|opus|3gp|mp4|webm)$", RegexOption.IGNORE_CASE), " ")
      val stripped = noExt
          .replace(Regex("^\\s*\\d{1,3}[\\s._-]+"), " ")
          .replace(Regex("\\[.*?]"), " ")
          .replace(Regex("\\([^)]*(feat|ft\\.|official|video|audio|lyric|clipe|ao\\s*vivo|live|remaster|deluxe|edition|bonus|kbps|flac|mp3|wav|cd\\s*\\d+|disc\\s*\\d+|\\d{4})[^)]*\\)", RegexOption.IGNORE_CASE), " ")
          .replace(Regex("\\b(feat|ft|featuring|with)\\b.*$", RegexOption.IGNORE_CASE), " ")
      val nfd = Normalizer.normalize(stripped, Normalizer.Form.NFD)
      return nfd
          .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
          .lowercase()
          .replace(Regex("[^a-z0-9\\s]+"), " ")
          .replace(Regex("\\s+"), " ")
          .trim()
    }

    private fun tokenizeCoverText(raw: String?): Set<String> {
      val norm = normalizeCoverText(raw)
      if (norm.isEmpty()) return emptySet()
      val stopWords = setOf(
          "the", "and", "for", "with", "from", "feat", "ft", "vs", "del", "las", "los",
          "de", "da", "do", "dos", "das", "em", "na", "no", "nas", "nos", "com", "para",
          "official", "oficial", "audio", "video", "music", "musica", "lyric", "lyrics",
          "clipe", "original", "version", "versao", "edit", "mix", "hd", "hq", "kbps",
          "flac", "mp3", "remaster", "remastered", "album", "single", "track", "faixa",
          "unknown", "ao", "vivo", "live"
      )
      return norm.split(" ")
          .map { it.trim() }
          .filter { it.length >= 2 && it !in stopWords }
          .toSet()
    }

    private fun isUnwantedCoverVariant(candTitle: String, candAlbum: String, candArtist: String, expectedRaw: String): Boolean {
      val badKeywords = listOf(
          "karaoke", "tribute", "tributo", "cover version", "instrumental",
          "8-bit", "8 bit", "lullaby", "ringtone", "nightcore", "sped up", "slowed",
          "originally performed", "in the style of", "made famous by"
      )
      val candCombined = normalizeCoverText("$candTitle $candAlbum $candArtist")
      val expCombined = normalizeCoverText(expectedRaw)
      return badKeywords.any { kw ->
        val kwNorm = normalizeCoverText(kw)
        kwNorm.isNotEmpty() && candCombined.contains(kwNorm) && !expCombined.contains(kwNorm)
      }
    }

    private fun scoreCoverCandidate(
        expectedArtist: String,
        expectedTitle: String,
        expectedAlbum: String,
        candArtist: String,
        candTitle: String,
        candAlbum: String
    ): Int {
      val expTitleNorm = normalizeCoverText(expectedTitle)
      val expArtistNorm = normalizeCoverText(expectedArtist)
      val expAlbumNorm = normalizeCoverText(expectedAlbum)

      val candTitleNorm = normalizeCoverText(candTitle)
      val candArtistNorm = normalizeCoverText(candArtist)
      val candAlbumNorm = normalizeCoverText(candAlbum)

      if (isUnwantedCoverVariant(candTitle, candAlbum, candArtist, "$expectedArtist $expectedTitle $expectedAlbum")) {
        return -100
      }

      val expTitleTokens = tokenizeCoverText(expectedTitle)
      val expArtistTokens = tokenizeCoverText(expectedArtist)
      val expAlbumTokens = tokenizeCoverText(expectedAlbum)
      val candTitleTokens = tokenizeCoverText(candTitle)
      val candArtistTokens = tokenizeCoverText(candArtist)
      val candAlbumTokens = tokenizeCoverText(candAlbum)

      var score = 0
      var artistMatched = false
      var titleMatched = false

      if (expTitleNorm.isNotEmpty() && candTitleNorm.isNotEmpty()) {
        when {
          candTitleNorm == expTitleNorm -> {
            score += 55
            titleMatched = true
          }
          candTitleNorm.contains(expTitleNorm) || expTitleNorm.contains(candTitleNorm) -> {
            score += 36
            titleMatched = true
          }
          expTitleTokens.isNotEmpty() && candTitleTokens.isNotEmpty() -> {
            val overlap = expTitleTokens.intersect(candTitleTokens).size
            val ratio = overlap.toDouble() / expTitleTokens.size.toDouble()
            if (overlap > 0 && ratio >= 0.5) {
              score += (35 * ratio).toInt()
              titleMatched = true
            } else if (overlap > 0) {
              score += 10
            } else {
              score -= 35
            }
          }
        }
      }

      if (expArtistNorm.isNotEmpty() && candArtistNorm.isNotEmpty()) {
        when {
          candArtistNorm == expArtistNorm -> {
            score += 50
            artistMatched = true
          }
          candArtistNorm.contains(expArtistNorm) || expArtistNorm.contains(candArtistNorm) -> {
            score += 38
            artistMatched = true
          }
          expArtistTokens.isNotEmpty() && candArtistTokens.isNotEmpty() -> {
            val overlap = expArtistTokens.intersect(candArtistTokens).size
            val ratio = overlap.toDouble() / expArtistTokens.size.toDouble()
            if (overlap > 0 && ratio >= 0.5) {
              score += (36 * ratio).toInt()
              artistMatched = true
            } else if (overlap > 0) {
              score += 12
              artistMatched = true
            } else {
              // Strong penalty when expected artist is known and doesn't match at all
              score -= 60
            }
          }
          else -> score -= 45
        }
      }

      if (expAlbumNorm.isNotEmpty() && candAlbumNorm.isNotEmpty()) {
        if (candAlbumNorm == expAlbumNorm) {
          score += 24
        } else if (candAlbumNorm.contains(expAlbumNorm) || expAlbumNorm.contains(candAlbumNorm)) {
          score += 14
        } else if (expAlbumTokens.isNotEmpty() && candAlbumTokens.isNotEmpty()) {
          val overlap = expAlbumTokens.intersect(candAlbumTokens).size
          if (overlap > 0) score += 8
        }
      }

      // If no structured artist/title were separated, fall back to combined token coverage against expectedAlbum/query
      if (expTitleNorm.isEmpty() && expArtistNorm.isEmpty() && expAlbumTokens.isNotEmpty()) {
        val allCandTokens = candTitleTokens + candArtistTokens + candAlbumTokens
        val overlap = expAlbumTokens.intersect(allCandTokens).size
        val ratio = overlap.toDouble() / expAlbumTokens.size.toDouble()
        if (ratio >= 0.65) {
          score = (ratio * 85).toInt()
        } else {
          return -50
        }
      }

      // Strict mismatch guard: if both artist and title were given, require at least artist match OR very strong exact title+album
      if (expArtistNorm.isNotEmpty() && expTitleNorm.isNotEmpty()) {
        if (!artistMatched) return -50
        if (!titleMatched && expAlbumNorm.isEmpty()) return -30
      }

      // Slight bonus for original studio albums over "greatest hits / compilation"
      if (candAlbumNorm.contains("greatest hits") || candAlbumNorm.contains("best of") || candAlbumNorm.contains("collection")) {
        score -= 5
      }

      return score
    }

    private fun resolveBestCoverFromApis(
        expectedArtist: String,
        expectedTitle: String,
        expectedAlbum: String,
        queriesToTry: List<String>
    ): String? {
      var bestUrl: String? = null
      var bestScore = 0
      val minThreshold = if (normalizeCoverText(expectedArtist).isNotEmpty() && normalizeCoverText(expectedTitle).isNotEmpty()) 58 else 55

      for (q in queriesToTry) {
        val encoded = try { URLEncoder.encode(q, "UTF-8") } catch (_: Exception) { continue }

        // 1. Deezer Search API (limit=8 for proper scoring)
        try {
          val req = Request.Builder()
              .url("https://api.deezer.com/search?q=$encoded&limit=8")
              .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/1.0")
              .build()
          okHttpClient.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
              val bodyStr = resp.body?.string() ?: ""
              val json = JSONObject(bodyStr)
              val dataArr = json.optJSONArray("data")
              if (dataArr != null) {
                for (i in 0 until dataArr.length()) {
                  val item = dataArr.optJSONObject(i) ?: continue
                  val cTitle = item.optString("title", "")
                  val cArtist = item.optJSONObject("artist")?.optString("name", "") ?: ""
                  val albumObj = item.optJSONObject("album")
                  val cAlbum = albumObj?.optString("title", "") ?: ""
                  val coverBig = albumObj?.optString("cover_xl")?.takeIf { it.startsWith("http") }
                      ?: albumObj?.optString("cover_big")?.takeIf { it.startsWith("http") }
                      ?: albumObj?.optString("cover_medium")?.takeIf { it.startsWith("http") }
                      ?: continue
                  val s = scoreCoverCandidate(expectedArtist, expectedTitle, expectedAlbum, cArtist, cTitle, cAlbum)
                  if (s >= minThreshold && s > bestScore) {
                    bestScore = s
                    bestUrl = coverBig
                  }
                }
              }
            }
          }
        } catch (_: Exception) {}

        if (bestScore >= 95 && bestUrl != null) return bestUrl

        // 2. iTunes Search API (Song entity, limit=8)
        try {
          val req = Request.Builder()
              .url("https://itunes.apple.com/search?term=$encoded&media=music&entity=song&limit=8&country=BR")
              .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/1.0")
              .build()
          okHttpClient.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
              val bodyStr = resp.body?.string() ?: ""
              val json = JSONObject(bodyStr)
              val resultsArr = json.optJSONArray("results")
              if (resultsArr != null) {
                for (i in 0 until resultsArr.length()) {
                  val item = resultsArr.optJSONObject(i) ?: continue
                  val art100 = item.optString("artworkUrl100", "")
                  if (!art100.startsWith("http")) continue
                  val cTitle = item.optString("trackName", "")
                  val cArtist = item.optString("artistName", "")
                  val cAlbum = item.optString("collectionName", "")
                  val s = scoreCoverCandidate(expectedArtist, expectedTitle, expectedAlbum, cArtist, cTitle, cAlbum)
                  if (s >= minThreshold && s > bestScore) {
                    bestScore = s
                    bestUrl = art100.replace("100x100bb", "600x600bb")
                  }
                }
              }
            }
          }
        } catch (_: Exception) {}

        if (bestScore >= 95 && bestUrl != null) return bestUrl

        // 3. iTunes Search API (Album entity, limit=6) - only when album or artist+album is targeted
        if (expectedAlbum.isNotBlank() || expectedTitle.isBlank()) {
          try {
            val req = Request.Builder()
                .url("https://itunes.apple.com/search?term=$encoded&media=music&entity=album&limit=6&country=BR")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/1.0")
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
              if (resp.isSuccessful) {
                val bodyStr = resp.body?.string() ?: ""
                val json = JSONObject(bodyStr)
                val resultsArr = json.optJSONArray("results")
                if (resultsArr != null) {
                  for (i in 0 until resultsArr.length()) {
                    val item = resultsArr.optJSONObject(i) ?: continue
                    val art100 = item.optString("artworkUrl100", "")
                    if (!art100.startsWith("http")) continue
                    val cArtist = item.optString("artistName", "")
                    val cAlbum = item.optString("collectionName", "")
                    val s = scoreCoverCandidate(expectedArtist, expectedTitle.ifBlank { expectedAlbum }, expectedAlbum, cArtist, cAlbum, cAlbum)
                    if (s >= minThreshold && s > bestScore) {
                      bestScore = s
                      bestUrl = art100.replace("100x100bb", "600x600bb")
                    }
                  }
                }
              }
            }
          } catch (_: Exception) {}
        }

        if (bestScore >= 80 && bestUrl != null) return bestUrl
      }

      return if (bestScore >= minThreshold) bestUrl else null
    }

    @JavascriptInterface
    fun searchCoverArtMatchedAsync(artist: String, title: String, album: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanA = artist.trim()
        val cleanT = title.trim()
        val cleanAlb = album.trim()
        val queries = mutableListOf<String>()
        if (cleanA.length >= 2 && cleanT.length >= 2) {
          queries.add("$cleanA $cleanT")
        }
        if (cleanA.length >= 2 && cleanAlb.length >= 2 && !cleanAlb.equals(cleanT, ignoreCase = true)) {
          queries.add("$cleanA $cleanAlb")
        }
        if (cleanA.isEmpty() && cleanT.length >= 3) {
          queries.add(cleanT)
        }
        if (cleanA.isEmpty() && cleanT.isEmpty() && cleanAlb.length >= 3) {
          queries.add(cleanAlb)
        }

        val foundCoverUrl = resolveBestCoverFromApis(cleanA, cleanT, cleanAlb, queries.distinct())
        withContext(Dispatchers.Main) {
          val quotedUrl = if (foundCoverUrl != null) JSONObject.quote(foundCoverUrl) else "null"
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onNativeCoverLoaded) { window.onNativeCoverLoaded($quotedCb, $quotedUrl); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun searchCoverArtAsync(query: String, fallbackQuery: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val queriesToTry = listOf(query.trim(), fallbackQuery.trim()).filter { it.length >= 2 }.distinct()
        val foundCoverUrl = resolveBestCoverFromApis("", "", query.trim(), queriesToTry)

        withContext(Dispatchers.Main) {
          val quotedUrl = if (foundCoverUrl != null) JSONObject.quote(foundCoverUrl) else "null"
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onNativeCoverLoaded) { window.onNativeCoverLoaded($quotedCb, $quotedUrl); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun fetchUrlNativeAsync(url: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val bodyStr =
            try {
              if (!url.startsWith("https://") && !url.startsWith("http://")) {
                ""
              } else {
                val req =
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                        .header("Accept", "application/json, text/plain, */*")
                        .build()
                okHttpClient.newCall(req).execute().use { resp ->
                  if (resp.isSuccessful) {
                    resp.body?.string() ?: ""
                  } else {
                    ""
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveBridge", "fetchUrlNativeAsync error ($url): ${e.message}")
              ""
            }

        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(bodyStr)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onNativeUrlFetched) { window.onNativeUrlFetched($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun fetchRadioIcyMetaAsync(url: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        var titleOut = ""
        var icyNameOut = ""
        try {
          if (url.startsWith("https://") || url.startsWith("http://")) {
            val req =
                Request.Builder()
                    .url(url)
                    .header("User-Agent", "SoundWave/1.5")
                    .header("Icy-MetaData", "1")
                    .header("Accept", "*/*")
                    .build()
            val icyClient =
                okHttpClient.newBuilder()
                    .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
            icyClient.newCall(req).execute().use { resp ->
              icyNameOut = (resp.header("icy-name") ?: "").trim()
              val metaInt = resp.header("icy-metaint")?.toIntOrNull() ?: 0
              val body = resp.body
              if (metaInt in 1..131072 && body != null) {
                val input = body.byteStream()
                var skipped = 0
                val skipBuf = ByteArray(4096)
                while (skipped < metaInt) {
                  val toRead = minOf(skipBuf.size, metaInt - skipped)
                  val n = input.read(skipBuf, 0, toRead)
                  if (n <= 0) break
                  skipped += n
                }
                if (skipped == metaInt) {
                  val lenByte = input.read()
                  if (lenByte > 0) {
                    val metaLen = minOf(lenByte * 16, 4096)
                    val metaBytes = ByteArray(metaLen)
                    var readMeta = 0
                    while (readMeta < metaLen) {
                      val n = input.read(metaBytes, readMeta, metaLen - readMeta)
                      if (n <= 0) break
                      readMeta += n
                    }
                    val metaStr = String(metaBytes, 0, readMeta, Charsets.UTF_8).replace("\u0000", "").trim()
                    val m = Regex("StreamTitle='(.*?)';", RegexOption.IGNORE_CASE).find(metaStr)
                        ?: Regex("StreamTitle='([^']*)", RegexOption.IGNORE_CASE).find(metaStr)
                    val rawTitle = (m?.groupValues?.getOrNull(1) ?: "").trim()
                    val low = rawTitle.lowercase()
                    val isJunk = rawTitle.length < 3 ||
                        rawTitle == "-" ||
                        rawTitle.matches(Regex("^[\\s\\-•|]+$")) ||
                        low.contains("now playing info goes here") ||
                        low == "unknown" ||
                        low == "stream"
                    if (!isJunk) {
                      titleOut = rawTitle
                    }
                  }
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWaveRadio", "ICY meta error ($url): ${e.message}")
        }

        val jsonOut = JSONObject().apply {
          put("title", titleOut)
          put("icyName", icyNameOut)
        }.toString()

        withContext(Dispatchers.Main) {
          val quotedJson = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onRadioIcyMetaFetched) { window.onRadioIcyMetaFetched($quotedCb, $quotedJson); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun getLastHttpDebug(): String = lastHttpDebugInfo

    @JavascriptInterface
    fun httpRequestNativeAsync(
        method: String,
        url: String,
        headersJson: String,
        body: String,
        timeoutMs: Int,
        callbackId: String
    ) {
      val startedAt = System.currentTimeMillis()
      val cleanMethod = method.trim().uppercase().ifEmpty { "GET" }
      val shortUrl = if (url.length > 72) url.take(72) + "..." else url
      lastHttpDebugInfo = "queued $cleanMethod $shortUrl"

      val t = Thread {
        val resultJson = JSONObject()
        val allowedMethods = setOf("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH")
        var stage = "validate"

        try {
          if ((!url.startsWith("https://") && !url.startsWith("http://")) || cleanMethod !in allowedMethods) {
            lastHttpDebugInfo = "invalid $cleanMethod $shortUrl"
            resultJson.put("ok", false)
            resultJson.put("status", 0)
            resultJson.put("statusText", "")
            resultJson.put("body", "")
            resultJson.put("contentType", "")
            resultJson.put("errorType", "INVALID_REQUEST")
            resultJson.put("error", "URL ou método HTTP inválido")
          } else {
            val clampedTimeout = timeoutMs.coerceIn(3500, 120_000).toLong()
            val reqClient =
                slskdHttpClient.newBuilder()
                    .connectTimeout(clampedTimeout.coerceAtMost(30_000L), TimeUnit.MILLISECONDS)
                    .readTimeout(clampedTimeout, TimeUnit.MILLISECONDS)
                    .writeTimeout(clampedTimeout.coerceAtMost(30_000L), TimeUnit.MILLISECONDS)
                    .callTimeout(clampedTimeout + 5000L, TimeUnit.MILLISECONDS)
                    .build()

            stage = "build_req"
            var contentType = "application/json; charset=utf-8"
            var hasUserAgent = false
            val reqBuilder = Request.Builder().url(url).header("Connection", "close")

            try {
              if (headersJson.isNotBlank()) {
                val hObj = JSONObject(headersJson)
                val keys = hObj.keys()
                while (keys.hasNext()) {
                  val key = keys.next()
                  val lowerKey = key.lowercase()
                  if (lowerKey == "host" || lowerKey == "content-length" || lowerKey == "connection") continue
                  val valStr = hObj.optString(key, "")
                  if (valStr.isNotEmpty()) {
                    reqBuilder.header(key, valStr)
                    if (lowerKey == "content-type") contentType = valStr
                    if (lowerKey == "user-agent") hasUserAgent = true
                  }
                }
              }
            } catch (_: Exception) {}

            if (!hasUserAgent) {
              reqBuilder.header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
            }

            val reqBody =
                when (cleanMethod) {
                  "POST", "PUT", "PATCH" -> {
                    val mediaType =
                        try {
                          contentType.toMediaType()
                        } catch (_: Exception) {
                          "application/json; charset=utf-8".toMediaType()
                        }
                    body.toRequestBody(mediaType)
                  }
                  else -> null
                }
            reqBuilder.method(cleanMethod, reqBody)
            val okReq = reqBuilder.build()

            stage = "executing"
            lastHttpDebugInfo = "exec $cleanMethod $shortUrl"
            reqClient.newCall(okReq).execute().use { resp ->
              stage = "read_body"
              val code = resp.code
              val msg = resp.message
              val ct = resp.header("Content-Type") ?: ""
              val respBody = if (cleanMethod == "HEAD") "" else (resp.body?.string() ?: "")
              val elapsed = System.currentTimeMillis() - startedAt
              lastHttpDebugInfo = "ok $code ${elapsed}ms $cleanMethod $shortUrl"
              resultJson.put("ok", resp.isSuccessful)
              resultJson.put("status", code)
              resultJson.put("statusText", msg)
              resultJson.put("body", respBody)
              resultJson.put("contentType", ct)
              resultJson.put("errorType", "")
              resultJson.put("error", "")
            }
          }
        } catch (e: Throwable) {
          val elapsed = System.currentTimeMillis() - startedAt
          val errType =
              when (e) {
                is java.net.SocketTimeoutException -> "TimeoutError"
                is javax.net.ssl.SSLException -> "SSLError"
                is java.net.UnknownHostException -> "DNSError"
                is java.net.ConnectException -> "ConnectionError"
                else -> e.javaClass.simpleName
              }
          val detail = "${e.javaClass.simpleName}: ${e.message ?: "falha"} (stage=$stage, ${elapsed}ms)"
          lastHttpDebugInfo = "err $errType $stage ${elapsed}ms $shortUrl: ${e.message ?: ""}"
          Log.w("SoundWaveBridge", "httpRequestNativeAsync error ($cleanMethod $url): $detail")
          resultJson.put("ok", false)
          resultJson.put("status", 0)
          resultJson.put("statusText", "")
          resultJson.put("body", "")
          resultJson.put("contentType", "")
          resultJson.put("errorType", errType)
          resultJson.put("error", detail)
        }

        val payloadStr =
            try {
              resultJson.toString()
            } catch (_: Throwable) {
              "{\"ok\":false,\"status\":0,\"errorType\":\"SerializeError\",\"error\":\"Erro ao serializar resposta\"}"
            }

        runOnUiThread {
          try {
            val wv = webView
            if (wv != null) {
              val quotedPayload = JSONObject.quote(payloadStr)
              val quotedCb = JSONObject.quote(callbackId)
              wv.evaluateJavascript(
                  "if (window.onNativeHttpResponse) { window.onNativeHttpResponse($quotedCb, $quotedPayload); }",
                  null)
            } else {
              lastHttpDebugInfo = "webview_null $shortUrl"
            }
          } catch (uiErr: Throwable) {
            lastHttpDebugInfo = "ui_err ${uiErr.javaClass.simpleName}: ${uiErr.message}"
          }
        }
      }
      t.isDaemon = true
      t.name = "slskd-http-${System.nanoTime()}"
      t.start()
    }

    private fun parseIso8601DurationToSeconds(iso: String?): Int {
      if (iso.isNullOrEmpty()) return 0
      val regex = Regex("PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?", RegexOption.IGNORE_CASE)
      val match = regex.find(iso) ?: return 0
      val hours = match.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
      val minutes = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
      val seconds = match.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
      return (hours * 3600) + (minutes * 60) + seconds
    }

    private fun parseHumanDurationToSeconds(text: String?): Int {
      if (text.isNullOrEmpty()) return 0
      val parts = text.trim().split(":").mapNotNull { it.trim().toIntOrNull() }
      return when (parts.size) {
        2 -> (parts[0] * 60) + parts[1]
        3 -> (parts[0] * 3600) + (parts[1] * 60) + parts[2]
        else -> 0
      }
    }

    private fun isOfficialMusicChannelOrRelease(channelName: String, title: String, isVerifiedBadge: Boolean): Boolean {
      val c = channelName.lowercase()
      val t = title.lowercase()

      // Descartar pessoas comuns, amadores, reacts, tutoriais e ruídos
      val amateurKeywords = listOf(
          "react", "reagindo", "como tocar", "aula de", "aula violao", "aula guitarra",
          "karaoke", "playback", "status whatsapp", "status para whatsapp", "tipografia",
          "slowed", "reverb", "bass boosted", "8d audio", "gameplay", "vlog",
          "cover amador", "ao vivo no churrasco", "parodia", "churrasco", "trolagem",
          "unboxing", "review", "resenha", "tutorial", "podcast", "corte de podcast", "cortes"
      )
      if (amateurKeywords.any { t.contains(it) || c.contains(it) }) {
        return false
      }

      if (isVerifiedBadge) return true

      // Padrões de canais oficiais e gravadoras
      val officialChannelPatterns = listOf(
          " - topic", "vevo", "oficial", "official", "gravadora", "records", "music",
          "som livre", "warner music", "universal music", "sony music", "kondzilla",
          "gr6 explode", "workshow", "audiomix", "love funk", "legenda funk",
          "deckdisc", "mk music", "todah music", "bizzu", "sua musica", "radar records",
          "spinnin", "ultra records", "sertanejo", "pagode", "funk"
      )
      if (officialChannelPatterns.any { c.contains(it) }) return true

      // Padrões de títulos oficiais de lançamentos
      val officialTitlePatterns = listOf(
          "clipe oficial", "vídeo oficial", "video oficial", "áudio oficial", "audio oficial",
          "official music video", "official video", "official audio", "visualizer oficial",
          "lyric video oficial", "ao vivo oficial", "dvd oficial", "single oficial",
          "oficial video", "official lyric video"
      )
      if (officialTitlePatterns.any { t.contains(it) }) return true

      return false
    }

    private fun extractVideoRenderersFromJson(
        node: Any?,
        outList: MutableList<JSONObject>,
        seenIds: MutableSet<String>,
        onlyOfficial: Boolean = false,
        depth: Int = 0
    ) {
      if (node == null || outList.size >= 24 || depth > 20) return
      when (node) {
        is JSONObject -> {
          if (node.has("videoRenderer")) {
            val vr = node.optJSONObject("videoRenderer")
            val videoId = vr?.optString("videoId") ?: ""
            if (videoId.length == 11 && !seenIds.contains(videoId)) {
              val titleRuns = vr?.optJSONObject("title")?.optJSONArray("runs")
              val rawTitle =
                  if (titleRuns != null && titleRuns.length() > 0) {
                    titleRuns.optJSONObject(0)?.optString("text") ?: ""
                  } else {
                    vr?.optJSONObject("title")?.optString("simpleText") ?: ""
                  }
              if (rawTitle.isNotEmpty()) {
                val ownerRuns =
                    vr?.optJSONObject("ownerText")?.optJSONArray("runs")
                        ?: vr?.optJSONObject("longBylineText")?.optJSONArray("runs")
                        ?: vr?.optJSONObject("shortBylineText")?.optJSONArray("runs")
                val channelName =
                    if (ownerRuns != null && ownerRuns.length() > 0) {
                      ownerRuns.optJSONObject(0)?.optString("text") ?: "Canal YouTube"
                    } else {
                      "Canal YouTube"
                    }

                val ownerBadges = vr?.optJSONArray("ownerBadges")
                var isVerified = false
                if (ownerBadges != null) {
                  for (b in 0 until ownerBadges.length()) {
                    val bObj = ownerBadges.optJSONObject(b)?.optJSONObject("metadataBadgeRenderer")
                    val style = bObj?.optString("style") ?: ""
                    val tooltip = bObj?.optString("tooltip") ?: ""
                    if (style.contains("VERIFIED") || style.contains("ARTIST") ||
                        tooltip.contains("Oficial", ignoreCase = true) ||
                        tooltip.contains("Official", ignoreCase = true) ||
                        tooltip.contains("Verificado", ignoreCase = true)) {
                      isVerified = true
                      break
                    }
                  }
                }

                val isOfficial = isOfficialMusicChannelOrRelease(channelName, rawTitle, isVerified)
                if (!onlyOfficial || isOfficial) {
                  val lengthStr =
                      vr?.optJSONObject("lengthText")?.optString("simpleText")
                          ?: vr?.optJSONObject("lengthText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                          ?: ""
                  val durSecs = parseHumanDurationToSeconds(lengthStr)
                  val thumbUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                  // Detect active LIVE broadcast from badges, overlays, or watching viewCountText
                  var isLiveBroadcast = false
                  val vrBadges = vr?.optJSONArray("badges")
                  if (vrBadges != null) {
                    for (b in 0 until vrBadges.length()) {
                      val mBadge = vrBadges.optJSONObject(b)?.optJSONObject("metadataBadgeRenderer") ?: continue
                      val bStyle = mBadge.optString("style", "")
                      val bLabel = mBadge.optString("label", "")
                      if (bStyle.contains("LIVE_NOW", ignoreCase = true) ||
                          bLabel.equals("AO VIVO", ignoreCase = true) ||
                          bLabel.equals("LIVE", ignoreCase = true)) {
                        isLiveBroadcast = true
                        break
                      }
                    }
                  }
                  if (!isLiveBroadcast) {
                    val overlays = vr?.optJSONArray("thumbnailOverlays")
                    if (overlays != null) {
                      for (o in 0 until overlays.length()) {
                        val tsOverlay = overlays.optJSONObject(o)?.optJSONObject("thumbnailOverlayTimeStatusRenderer") ?: continue
                        if (tsOverlay.optString("style", "").equals("LIVE", ignoreCase = true)) {
                          isLiveBroadcast = true
                          break
                        }
                      }
                    }
                  }
                  val viewRuns = vr?.optJSONObject("viewCountText")?.optJSONArray("runs")
                  val viewCountRaw = if (viewRuns != null && viewRuns.length() > 0) {
                    val sb = StringBuilder()
                    for (rIdx in 0 until viewRuns.length()) {
                      sb.append(viewRuns.optJSONObject(rIdx)?.optString("text") ?: "")
                    }
                    sb.toString().trim()
                  } else {
                    vr?.optJSONObject("viewCountText")?.optString("simpleText", "")?.trim() ?: ""
                  }
                  val viewLower = viewCountRaw.lowercase()
                  val isWatchingText = viewLower.contains("assistindo") || viewLower.contains("watching")
                  if (isWatchingText && lengthStr.isEmpty()) {
                    isLiveBroadcast = true
                  }
                  val viewerCountLabel = if (isLiveBroadcast && viewCountRaw.isNotEmpty() &&
                      (isWatchingText || !viewLower.contains("visualiza"))) {
                    viewCountRaw
                  } else {
                    ""
                  }

                  val publishedTimeStr =
                      vr?.optJSONObject("publishedTimeText")?.optString("simpleText")
                          ?: vr?.optJSONObject("publishedTimeText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                          ?: ""
                  val pubLower = publishedTimeStr.lowercase()
                  val isUnder24h = isLiveBroadcast || (pubLower.isNotEmpty() &&
                      (pubLower.contains("hora") || pubLower.contains("hour") ||
                          pubLower.contains("minuto") || pubLower.contains("minute") ||
                          pubLower.contains("segundo") || pubLower.contains("second") ||
                          pubLower.contains("agora") || pubLower.contains("just now")) &&
                      !pubLower.contains("dia") && !pubLower.contains("day") &&
                      !pubLower.contains("semana") && !pubLower.contains("week") &&
                      !pubLower.contains("mês") && !pubLower.contains("mes") && !pubLower.contains("month") &&
                      !pubLower.contains("ano") && !pubLower.contains("year"))

                  val numMatch = Regex("(\\d+)").find(pubLower)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 1L
                  val isWeek = pubLower.contains("semana") || pubLower.contains("week")
                  val isMonth = pubLower.contains("mês") || pubLower.contains("mes") || pubLower.contains("month")
                  val isYear = pubLower.contains("ano") || pubLower.contains("year")
                  val approxAgeMs = when {
                    isLiveBroadcast -> 0L
                    pubLower.contains("agora") || pubLower.contains("just now") -> 60_000L
                    pubLower.contains("segundo") || pubLower.contains("second") -> numMatch * 1000L
                    pubLower.contains("minuto") || pubLower.contains("minute") -> numMatch * 60_000L
                    pubLower.contains("hora") || pubLower.contains("hour") -> numMatch * 3_600_000L
                    pubLower.contains("dia") || pubLower.contains("day") -> numMatch * 86_400_000L
                    isWeek -> numMatch * 7L * 86_400_000L
                    isMonth -> numMatch * 30L * 86_400_000L
                    isYear -> numMatch * 365L * 86_400_000L
                    else -> if (isUnder24h) 3_600_000L else 180L * 86_400_000L
                  }
                  val approxAgeSec = approxAgeMs / 1000L
                  val approxIso = java.time.Instant.ofEpochMilli(System.currentTimeMillis() - approxAgeMs).toString()

                  seenIds.add(videoId)
                  outList.add(
                      JSONObject().apply {
                        put("videoId", videoId)
                        put("title", rawTitle)
                        put("channelTitle", channelName)
                        put("thumbnailUrl", thumbUrl)
                        put("duration", if (isLiveBroadcast) 0 else durSecs)
                        put("durationText", if (isLiveBroadcast) "AO VIVO" else lengthStr)
                        put("publishedTimeText", if (isLiveBroadcast && publishedTimeStr.isEmpty()) "Ao vivo agora" else publishedTimeStr)
                        put("publishedAgeSeconds", approxAgeSec)
                        put("publishedAt", approxIso)
                        put("isNew24h", isUnder24h)
                        put("isLive", isLiveBroadcast)
                        put("viewerCountText", viewerCountLabel)
                        put("isOfficial", isOfficial)
                        put("isVerified", isVerified)
                        put("source", if (isOfficial) "YouTube Oficial" else "YouTube")
                      })
                }
              }
            }
          }
          val keys = node.keys()
          while (keys.hasNext() && outList.size < 24) {
            val k = keys.next()
            if (k == "responseContext" ||
                k == "topbar" ||
                k == "header" ||
                k == "footer" ||
                k == "microformat" ||
                k == "frameworkUpdates" ||
                k == "thumbnail" ||
                k == "menu" ||
                k == "navigationEndpoint" ||
                k == "trackingParams" ||
                k == "badges" ||
                k == "channelThumbnailSupportedRenderers" ||
                k == "detailedMetadataSnippets" ||
                k == "expandableMetadata" ||
                k == "adSlotRenderer" ||
                k == "promotedSparklesWebRenderer" ||
                k == "searchPyvRenderer" ||
                k == "refinementCardRenderer") {
              continue
            }
            extractVideoRenderersFromJson(node.opt(k), outList, seenIds, onlyOfficial, depth + 1)
          }
        }
        is org.json.JSONArray -> {
          for (i in 0 until node.length()) {
            if (outList.size >= 24) break
            extractVideoRenderersFromJson(node.opt(i), outList, seenIds, onlyOfficial, depth + 1)
          }
        }
      }
    }

    @JavascriptInterface
    fun searchYouTubeVideosAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val cacheKey = cleanQuery.lowercase()
        val now = System.currentTimeMillis()
        val cached = if (cacheKey.length >= 2) ytSearchCache[cacheKey] else null
        if (cached != null && (now - cached.first) < 15 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeSearchLoaded) { window.onYouTubeSearchLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val resultsArray = org.json.JSONArray()
        val seenVideoIds = mutableSetOf<String>()

        if (cleanQuery.length >= 2) {
          val encoded = try { URLEncoder.encode(cleanQuery, "UTF-8") } catch (_: Exception) { "" }
          val apiKey = try { BuildConfig.YOUTUBE_API_KEY.trim() } catch (_: Exception) { "" }

          // 1. Primary: Official YouTube Data API v3 (only if configured and not quota-blocked)
          if (encoded.isNotEmpty() &&
              now > ytApiKeyBlockedUntil &&
              apiKey.isNotEmpty() &&
              apiKey != "MY_YOUTUBE_API_KEY" &&
              !apiKey.startsWith("YOUR_")) {
            try {
              val searchUrl =
                  "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&videoEmbeddable=true&order=relevance&maxResults=22&q=$encoded&key=$apiKey"
              val req =
                  Request.Builder()
                      .url(searchUrl)
                      .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                      .header("Accept", "application/json")
                      .build()

              val tempItems = mutableListOf<JSONObject>()
              val idList = mutableListOf<String>()

              fastSearchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val bodyStr = resp.body?.string() ?: ""
                  val json = JSONObject(bodyStr)
                  val items = json.optJSONArray("items")
                  if (items != null) {
                    for (i in 0 until items.length()) {
                      val item = items.optJSONObject(i) ?: continue
                      val idObj = item.optJSONObject("id")
                      val videoId = idObj?.optString("videoId") ?: ""
                      val snippet = item.optJSONObject("snippet") ?: continue
                      if (videoId.isNotEmpty() && !seenVideoIds.contains(videoId)) {
                        seenVideoIds.add(videoId)
                        idList.add(videoId)
                        val title =
                            android.text.Html.fromHtml(
                                    snippet.optString("title", "Vídeo Musical"),
                                    android.text.Html.FROM_HTML_MODE_LEGACY)
                                .toString()
                        val channelTitle = snippet.optString("channelTitle", "YouTube")
                        val thumbs = snippet.optJSONObject("thumbnails")
                        val thumbUrl =
                            thumbs?.optJSONObject("high")?.optString("url")
                                ?: thumbs?.optJSONObject("medium")?.optString("url")
                                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                        tempItems.add(
                            JSONObject().apply {
                              put("videoId", videoId)
                              put("title", title)
                              put("channelTitle", channelTitle)
                              put("thumbnailUrl", thumbUrl)
                              put("duration", 0)
                              put("source", "YouTube Data API v3")
                            })
                      }
                    }
                  }
                } else if (resp.code == 400 || resp.code == 403 || resp.code == 429) {
                  ytApiKeyBlockedUntil = System.currentTimeMillis() + 10 * 60_000L
                }
              }

              if (idList.isNotEmpty()) {
                val durationMap = mutableMapOf<String, Int>()
                try {
                  val idsCsv = URLEncoder.encode(idList.joinToString(","), "UTF-8")
                  val detailsUrl =
                      "https://www.googleapis.com/youtube/v3/videos?part=contentDetails&id=$idsCsv&key=$apiKey"
                  val detailsReq =
                      Request.Builder()
                          .url(detailsUrl)
                          .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                          .build()
                  fastSearchHttpClient.newCall(detailsReq).execute().use { dResp ->
                    if (dResp.isSuccessful) {
                      val dJson = JSONObject(dResp.body?.string() ?: "{}")
                      val dItems = dJson.optJSONArray("items")
                      if (dItems != null) {
                        for (j in 0 until dItems.length()) {
                          val dObj = dItems.optJSONObject(j) ?: continue
                          val vId = dObj.optString("id")
                          val isoDur =
                              dObj.optJSONObject("contentDetails")?.optString("duration")
                          val secs = parseIso8601DurationToSeconds(isoDur)
                          if (vId.isNotEmpty() && secs > 0) {
                            durationMap[vId] = secs
                          }
                        }
                      }
                    }
                  }
                } catch (e: Exception) {
                  Log.w("SoundWaveYouTube", "Error fetching video durations: ${e.message}")
                }

                for (obj in tempItems) {
                  val vId = obj.optString("videoId")
                  if (durationMap.containsKey(vId)) {
                    obj.put("duration", durationMap[vId] ?: 0)
                  }
                  resultsArray.put(obj)
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "YouTube Data API v3 search error: ${e.message}")
            }
          }

          // 2. Fast InnerTube JSON API (~80KB JSON, ~300-600ms instead of 1.2MB HTML scraping)
          if (resultsArray.length() == 0) {
            try {
              val payload =
                  JSONObject()
                      .apply {
                        put(
                            "context",
                            JSONObject().apply {
                              put(
                                  "client",
                                  JSONObject().apply {
                                    put("clientName", "WEB")
                                    put("clientVersion", "2.20241120.01.00")
                                    put("hl", "pt")
                                    put("gl", "BR")
                                  })
                            })
                        put("query", cleanQuery)
                        put("params", "EgIQAQ==")
                      }
                      .toString()
              val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
              val innerReq =
                  Request.Builder()
                      .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                      .post(body)
                      .header(
                          "User-Agent",
                          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                      .header("Origin", "https://www.youtube.com")
                      .header("Referer", "https://www.youtube.com/")
                      .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8")
                      .build()

              fastSearchHttpClient.newCall(innerReq).execute().use { resp ->
                if (resp.isSuccessful) {
                  val jsonStr = resp.body?.string() ?: ""
                  if (jsonStr.isNotEmpty()) {
                    val rootObj = JSONObject(jsonStr)
                    val extracted = mutableListOf<JSONObject>()
                    extractVideoRenderersFromJson(rootObj, extracted, seenVideoIds)
                    for (item in extracted) {
                      resultsArray.put(item)
                    }
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "InnerTube fast search error: ${e.message}")
            }
          }

          // 3. HTML Fallback Discovery (only if InnerTube returned empty)
          if (resultsArray.length() == 0 && encoded.isNotEmpty()) {
            try {
              val ytSearchUrl = "https://www.youtube.com/results?search_query=$encoded&sp=EgIQAQ%3D%3D"
              val req =
                  Request.Builder()
                      .url(ytSearchUrl)
                      .header(
                          "User-Agent",
                          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                      .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8")
                      .build()
              fastSearchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val html = resp.body?.string() ?: ""
                  val marker = "var ytInitialData = "
                  val startIdx = html.indexOf(marker)
                  if (startIdx != -1) {
                    val jsonStart = startIdx + marker.length
                    val endIdx = html.indexOf(";</script>", jsonStart)
                    if (endIdx != -1) {
                      val rawJson = html.substring(jsonStart, endIdx).trim()
                      val rootObj = JSONObject(rawJson)
                      val extracted = mutableListOf<JSONObject>()
                      extractVideoRenderersFromJson(rootObj, extracted, seenVideoIds)
                      for (item in extracted) {
                        resultsArray.put(item)
                      }
                    }
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "YouTube fallback discovery error: ${e.message}")
            }
          }
        }

        val jsonOut = resultsArray.toString()
        if (resultsArray.length() > 0 && cacheKey.length >= 2) {
          if (ytSearchCache.size > 120) {
            ytSearchCache.clear()
          }
          ytSearchCache[cacheKey] = System.currentTimeMillis() to jsonOut
        }

        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeSearchLoaded) { window.onYouTubeSearchLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun searchYouTubeRecentVideosAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val cacheKey = "recent:" + cleanQuery.lowercase()
        val now = System.currentTimeMillis()
        val cached = if (cacheKey.length >= 9) ytSearchCache[cacheKey] else null
        if (cached != null && (now - cached.first) < 8 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeSearchLoaded) { window.onYouTubeSearchLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val collected = mutableListOf<JSONObject>()
        val seenVideoIds = mutableSetOf<String>()

        if (cleanQuery.length >= 2) {
          val encoded = try { URLEncoder.encode(cleanQuery, "UTF-8") } catch (_: Exception) { "" }
          val apiKey = try { BuildConfig.YOUTUBE_API_KEY.trim() } catch (_: Exception) { "" }

          // 1. Official YouTube Data API v3 sorted by date (if configured and not blocked)
          if (encoded.isNotEmpty() &&
              now > ytApiKeyBlockedUntil &&
              apiKey.isNotEmpty() &&
              apiKey != "MY_YOUTUBE_API_KEY" &&
              !apiKey.startsWith("YOUR_")) {
            try {
              val searchUrl =
                  "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&videoEmbeddable=true&order=date&maxResults=24&q=$encoded&key=$apiKey"
              val req =
                  Request.Builder()
                      .url(searchUrl)
                      .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                      .header("Accept", "application/json")
                      .build()

              val tempItems = mutableListOf<JSONObject>()
              val idList = mutableListOf<String>()

              fastSearchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val json = JSONObject(resp.body?.string() ?: "{}")
                  val items = json.optJSONArray("items")
                  if (items != null) {
                    for (i in 0 until items.length()) {
                      val item = items.optJSONObject(i) ?: continue
                      val videoId = item.optJSONObject("id")?.optString("videoId") ?: ""
                      val snippet = item.optJSONObject("snippet") ?: continue
                      if (videoId.isNotEmpty() && !seenVideoIds.contains(videoId)) {
                        seenVideoIds.add(videoId)
                        idList.add(videoId)
                        val title =
                            android.text.Html.fromHtml(
                                    snippet.optString("title", "Podcast"),
                                    android.text.Html.FROM_HTML_MODE_LEGACY)
                                .toString()
                        val channelTitle = snippet.optString("channelTitle", "Podcast")
                        val pubAt = snippet.optString("publishedAt", "")
                        val ageSec = try {
                          if (pubAt.isNotEmpty()) {
                            ((now - java.time.Instant.parse(pubAt).toEpochMilli()) / 1000L).coerceAtLeast(0L)
                          } else {
                            Long.MAX_VALUE / 4
                          }
                        } catch (_: Exception) {
                          Long.MAX_VALUE / 4
                        }
                        val thumbs = snippet.optJSONObject("thumbnails")
                        val thumbUrl =
                            thumbs?.optJSONObject("high")?.optString("url")
                                ?: thumbs?.optJSONObject("medium")?.optString("url")
                                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                        tempItems.add(
                            JSONObject().apply {
                              put("videoId", videoId)
                              put("title", title)
                              put("channelTitle", channelTitle)
                              put("thumbnailUrl", thumbUrl)
                              put("duration", 0)
                              put("publishedAt", pubAt)
                              put("publishedAgeSeconds", ageSec)
                              put("isNew24h", ageSec <= 86_400L)
                              put("source", "YouTube Data API v3")
                            })
                      }
                    }
                  }
                } else if (resp.code == 400 || resp.code == 403 || resp.code == 429) {
                  ytApiKeyBlockedUntil = System.currentTimeMillis() + 10 * 60_000L
                }
              }

              if (idList.isNotEmpty()) {
                val durationMap = mutableMapOf<String, Int>()
                try {
                  val idsCsv = URLEncoder.encode(idList.joinToString(","), "UTF-8")
                  val detailsUrl =
                      "https://www.googleapis.com/youtube/v3/videos?part=contentDetails&id=$idsCsv&key=$apiKey"
                  val detailsReq =
                      Request.Builder()
                          .url(detailsUrl)
                          .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                          .build()
                  fastSearchHttpClient.newCall(detailsReq).execute().use { dResp ->
                    if (dResp.isSuccessful) {
                      val dItems = JSONObject(dResp.body?.string() ?: "{}").optJSONArray("items")
                      if (dItems != null) {
                        for (j in 0 until dItems.length()) {
                          val dObj = dItems.optJSONObject(j) ?: continue
                          val vId = dObj.optString("id")
                          val secs = parseIso8601DurationToSeconds(dObj.optJSONObject("contentDetails")?.optString("duration"))
                          if (vId.isNotEmpty() && secs > 0) durationMap[vId] = secs
                        }
                      }
                    }
                  }
                } catch (_: Exception) {}
                for (obj in tempItems) {
                  val vId = obj.optString("videoId")
                  if (durationMap.containsKey(vId)) obj.put("duration", durationMap[vId] ?: 0)
                  collected.add(obj)
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "Recent Data API v3 error: ${e.message}")
            }
          }

          // 2. InnerTube WEB search sorted by Upload Date (CAISAhAB) + fallback relevance if sparse
          if (collected.size < 8) {
            val paramList = listOf("CAISAhAB", "EgIIBA==", "EgIQAQ==")
            for (ytParams in paramList) {
              if (collected.size >= 18) break
              try {
                val payload =
                    JSONObject()
                        .apply {
                          put(
                              "context",
                              JSONObject().apply {
                                put(
                                    "client",
                                    JSONObject().apply {
                                      put("clientName", "WEB")
                                      put("clientVersion", "2.20241120.01.00")
                                      put("hl", "pt")
                                      put("gl", "BR")
                                    })
                              })
                          put("query", cleanQuery)
                          put("params", ytParams)
                        }
                        .toString()
                val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
                val innerReq =
                    Request.Builder()
                        .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                        .post(body)
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                        .header("Origin", "https://www.youtube.com")
                        .header("Referer", "https://www.youtube.com/")
                        .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8")
                        .build()

                fastSearchHttpClient.newCall(innerReq).execute().use { resp ->
                  if (resp.isSuccessful) {
                    val jsonStr = resp.body?.string() ?: ""
                    if (jsonStr.isNotEmpty()) {
                      val extracted = mutableListOf<JSONObject>()
                      extractVideoRenderersFromJson(JSONObject(jsonStr), extracted, seenVideoIds)
                      collected.addAll(extracted)
                    }
                  }
                }
              } catch (e: Exception) {
                Log.w("SoundWaveYouTube", "Recent InnerTube error ($ytParams): ${e.message}")
              }
            }
          }

          // 3. HTML fallback sorted by Upload Date (sp=CAISAhAB)
          if (collected.isEmpty() && encoded.isNotEmpty()) {
            try {
              val ytSearchUrl = "https://www.youtube.com/results?search_query=$encoded&sp=CAISAhAB"
              val req =
                  Request.Builder()
                      .url(ytSearchUrl)
                      .header(
                          "User-Agent",
                          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                      .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8")
                      .build()
              fastSearchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val html = resp.body?.string() ?: ""
                  val marker = "var ytInitialData = "
                  val startIdx = html.indexOf(marker)
                  if (startIdx != -1) {
                    val jsonStart = startIdx + marker.length
                    val endIdx = html.indexOf(";</script>", jsonStart)
                    if (endIdx != -1) {
                      val extracted = mutableListOf<JSONObject>()
                      extractVideoRenderersFromJson(JSONObject(html.substring(jsonStart, endIdx).trim()), extracted, seenVideoIds)
                      collected.addAll(extracted)
                    }
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "Recent YouTube HTML fallback error: ${e.message}")
            }
          }
        }

        // Sort strictly newest -> oldest
        collected.sortBy { obj ->
          val age = obj.optLong("publishedAgeSeconds", Long.MAX_VALUE / 4)
          if (age >= 0L) age else Long.MAX_VALUE / 4
        }

        val resultsArray = org.json.JSONArray()
        for (item in collected.take(24)) {
          resultsArray.put(item)
        }

        val jsonOut = resultsArray.toString()
        if (resultsArray.length() > 0 && cacheKey.length >= 9) {
          if (ytSearchCache.size > 120) {
            ytSearchCache.clear()
          }
          ytSearchCache[cacheKey] = System.currentTimeMillis() to jsonOut
        }

        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeSearchLoaded) { window.onYouTubeSearchLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun searchYouTubeLiveVideosAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val cacheKey = "live:" + cleanQuery.lowercase()
        val now = System.currentTimeMillis()
        val cached = if (cacheKey.length >= 7) ytSearchCache[cacheKey] else null
        if (cached != null && (now - cached.first) < 90_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeSearchLoaded) { window.onYouTubeSearchLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val collected = mutableListOf<JSONObject>()
        val seenVideoIds = mutableSetOf<String>()

        if (cleanQuery.length >= 2) {
          val encoded = try { URLEncoder.encode(cleanQuery, "UTF-8") } catch (_: Exception) { "" }
          val apiKey = try { BuildConfig.YOUTUBE_API_KEY.trim() } catch (_: Exception) { "" }

          // 1. Official YouTube Data API v3 live broadcasts (if configured and not blocked)
          if (encoded.isNotEmpty() &&
              now > ytApiKeyBlockedUntil &&
              apiKey.isNotEmpty() &&
              apiKey != "MY_YOUTUBE_API_KEY" &&
              !apiKey.startsWith("YOUR_")) {
            try {
              val searchUrl =
                  "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&eventType=live&videoEmbeddable=true&maxResults=16&q=$encoded&key=$apiKey"
              val req =
                  Request.Builder()
                      .url(searchUrl)
                      .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                      .header("Accept", "application/json")
                      .build()

              fastSearchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val json = JSONObject(resp.body?.string() ?: "{}")
                  val items = json.optJSONArray("items")
                  if (items != null) {
                    for (i in 0 until items.length()) {
                      val item = items.optJSONObject(i) ?: continue
                      val videoId = item.optJSONObject("id")?.optString("videoId") ?: ""
                      val snippet = item.optJSONObject("snippet") ?: continue
                      if (videoId.isNotEmpty() && !seenVideoIds.contains(videoId)) {
                        seenVideoIds.add(videoId)
                        val title =
                            android.text.Html.fromHtml(
                                    snippet.optString("title", "Podcast ao vivo"),
                                    android.text.Html.FROM_HTML_MODE_LEGACY)
                                .toString()
                        val channelTitle = snippet.optString("channelTitle", "Podcast")
                        val thumbs = snippet.optJSONObject("thumbnails")
                        val thumbUrl =
                            thumbs?.optJSONObject("high")?.optString("url")
                                ?: thumbs?.optJSONObject("medium")?.optString("url")
                                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                        collected.add(
                            JSONObject().apply {
                              put("videoId", videoId)
                              put("title", title)
                              put("channelTitle", channelTitle)
                              put("thumbnailUrl", thumbUrl)
                              put("duration", 0)
                              put("durationText", "AO VIVO")
                              put("publishedTimeText", "Ao vivo agora")
                              put("publishedAgeSeconds", 0L)
                              put("isNew24h", true)
                              put("isLive", true)
                              put("viewerCountText", "")
                              put("source", "YouTube Live API")
                            })
                      }
                    }
                  }
                } else if (resp.code == 400 || resp.code == 403 || resp.code == 429) {
                  ytApiKeyBlockedUntil = System.currentTimeMillis() + 10 * 60_000L
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "Live Data API v3 error: ${e.message}")
            }
          }

          // 2. InnerTube WEB search filtered by LIVE broadcasts (EgJAAQ==)
          if (collected.size < 6) {
            try {
              val payload =
                  JSONObject()
                      .apply {
                        put(
                            "context",
                            JSONObject().apply {
                              put(
                                  "client",
                                  JSONObject().apply {
                                    put("clientName", "WEB")
                                    put("clientVersion", "2.20241120.01.00")
                                    put("hl", "pt")
                                    put("gl", "BR")
                                  })
                            })
                        put("query", cleanQuery)
                        put("params", "EgJAAQ==")
                      }
                      .toString()
              val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
              val innerReq =
                  Request.Builder()
                      .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                      .post(body)
                      .header(
                          "User-Agent",
                          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                      .header("Origin", "https://www.youtube.com")
                      .header("Referer", "https://www.youtube.com/")
                      .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8")
                      .build()

              fastSearchHttpClient.newCall(innerReq).execute().use { resp ->
                if (resp.isSuccessful) {
                  val jsonStr = resp.body?.string() ?: ""
                  if (jsonStr.isNotEmpty()) {
                    val extracted = mutableListOf<JSONObject>()
                    extractVideoRenderersFromJson(JSONObject(jsonStr), extracted, seenVideoIds)
                    for (obj in extracted) {
                      if (obj.optBoolean("isLive", false)) {
                        collected.add(obj)
                      }
                    }
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "Live InnerTube error: ${e.message}")
            }
          }

          // 3. HTML fallback filtered by Live (sp=EgJAAQ%3D%3D)
          if (collected.isEmpty() && encoded.isNotEmpty()) {
            try {
              val ytSearchUrl = "https://www.youtube.com/results?search_query=$encoded&sp=EgJAAQ%3D%3D"
              val req =
                  Request.Builder()
                      .url(ytSearchUrl)
                      .header(
                          "User-Agent",
                          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                      .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8")
                      .build()
              fastSearchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val html = resp.body?.string() ?: ""
                  val marker = "var ytInitialData = "
                  val startIdx = html.indexOf(marker)
                  if (startIdx != -1) {
                    val jsonStart = startIdx + marker.length
                    val endIdx = html.indexOf(";</script>", jsonStart)
                    if (endIdx != -1) {
                      val extracted = mutableListOf<JSONObject>()
                      extractVideoRenderersFromJson(JSONObject(html.substring(jsonStart, endIdx).trim()), extracted, seenVideoIds)
                      for (obj in extracted) {
                        if (obj.optBoolean("isLive", false)) {
                          collected.add(obj)
                        }
                      }
                    }
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveYouTube", "Live YouTube HTML fallback error: ${e.message}")
            }
          }
        }

        val resultsArray = org.json.JSONArray()
        for (item in collected.take(18)) {
          resultsArray.put(item)
        }

        val jsonOut = resultsArray.toString()
        if (cacheKey.length >= 7) {
          if (ytSearchCache.size > 120) {
            ytSearchCache.clear()
          }
          ytSearchCache[cacheKey] = System.currentTimeMillis() to jsonOut
        }

        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeSearchLoaded) { window.onYouTubeSearchLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    private fun extractInnerTubeRunsText(obj: JSONObject?): String {
      if (obj == null) return ""
      val runs = obj.optJSONArray("runs")
      if (runs != null && runs.length() > 0) {
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
          val t = runs.optJSONObject(i)?.optString("text") ?: ""
          sb.append(t)
        }
        return sb.toString().trim()
      }
      return obj.optString("simpleText", "").trim()
    }

    private fun pickBestInnerTubeThumbUrl(thumbnailsArr: org.json.JSONArray?): String {
      if (thumbnailsArr == null || thumbnailsArr.length() == 0) return ""
      var bestUrl = ""
      var bestW = -1
      var idealUrl = ""
      var idealW = Int.MAX_VALUE
      for (i in 0 until thumbnailsArr.length()) {
        val tObj = thumbnailsArr.optJSONObject(i) ?: continue
        val u = tObj.optString("url", "").trim()
        val w = tObj.optInt("width", 0)
        if (u.isEmpty()) continue
        if (w in 300..600 && w < idealW) {
          idealW = w
          idealUrl = u
        }
        if (w >= bestW || bestUrl.isEmpty()) {
          bestW = w
          bestUrl = u
        }
      }
      var chosen = if (idealUrl.isNotEmpty()) idealUrl else bestUrl
      if (chosen.startsWith("//")) chosen = "https:$chosen"
      // Crisp 384px artwork loads & decodes ~55% faster on mid/low-end phones than 544px q90
      if (chosen.contains("googleusercontent.com/") && chosen.contains("=w")) {
        chosen = chosen.replace(Regex("=w\\d+-h\\d+[^\"&\\s]*"), "=w384-h384-l82-rj")
      }
      return chosen
    }

    private fun postYouTubeMusicInnerTube(
        endpoint: String,
        extraParams: JSONObject,
        hl: String = "pt",
        gl: String = "BR"
    ): JSONObject? {
      val payload = JSONObject().apply {
        put(
            "context",
            JSONObject().apply {
              put(
                  "client",
                  JSONObject().apply {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", "1.20241120.01.00")
                    put("hl", hl)
                    put("gl", gl)
                  })
            })
        val keys = extraParams.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          put(k, extraParams.opt(k))
        }
      }
      val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
      val acceptLang = if (hl == "en") "en-US,en;q=0.9,pt-BR;q=0.8" else "pt-BR,pt;q=0.9,en-US;q=0.8"
      val req =
          Request.Builder()
              .url("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
              .post(body)
              .header(
                  "User-Agent",
                  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
              .header("Origin", "https://music.youtube.com")
              .header("Referer", "https://music.youtube.com/")
              .header("Accept-Language", acceptLang)
              .build()
      fastSearchHttpClient.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return null
        val str = resp.body?.string() ?: ""
        if (str.isEmpty()) return null
        return JSONObject(str)
      }
    }

    private fun findMusicObjectsByKey(node: Any?, targetKey: String, out: MutableList<JSONObject>, depth: Int = 0) {
      if (node == null || depth > 24 || out.size >= 120) return
      when (node) {
        is JSONObject -> {
          if (node.has(targetKey)) {
            val found = node.optJSONObject(targetKey)
            if (found != null) out.add(found)
          }
          val keys = node.keys()
          while (keys.hasNext() && out.size < 120) {
            val k = keys.next()
            if (k == "responseContext" || k == "frameworkUpdates" || k == "trackingParams") continue
            findMusicObjectsByKey(node.opt(k), targetKey, out, depth + 1)
          }
        }
        is org.json.JSONArray -> {
          for (i in 0 until node.length()) {
            if (out.size >= 120) break
            findMusicObjectsByKey(node.opt(i), targetKey, out, depth + 1)
          }
        }
      }
    }

    private fun parseAlbumListItemRenderer(item: JSONObject, fallbackRank: Int = 0): JSONObject? {
      val navBrowseId = item.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
      if (!navBrowseId.startsWith("MPREb_")) return null

      val flexCols = item.optJSONArray("flexColumns")
      val col0Runs = flexCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
      val title = extractInnerTubeRunsText(col0Runs)
      if (title.isEmpty()) return null

      val col1Obj = flexCols?.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
      val col1Runs = col1Obj?.optJSONArray("runs")
      val col1Full = extractInnerTubeRunsText(col1Obj)

      var artist = ""
      var year = ""
      var albumType = "Álbum"
      if (col1Runs != null) {
        val cleanParts = mutableListOf<String>()
        for (i in 0 until col1Runs.length()) {
          val r = col1Runs.optJSONObject(i) ?: continue
          val txt = r.optString("text", "").trim()
          if (txt.isEmpty() || txt == "•" || txt == "·" || txt == "-") continue
          val navId = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
          if (navId.startsWith("UC") && artist.isEmpty()) {
            artist = txt
          }
          cleanParts.add(txt)
        }
        if (cleanParts.isNotEmpty()) {
          val firstLower = cleanParts[0].lowercase()
          if (firstLower == "álbum" || firstLower == "album" || firstLower == "ep" || firstLower == "single") {
            albumType = cleanParts[0]
          }
          val lastPart = cleanParts.last()
          if (Regex("^\\d{4}$").matches(lastPart)) {
            year = lastPart
          }
          if (artist.isEmpty()) {
            val nonTypeNonYear = cleanParts.filter { p ->
              val pl = p.lowercase()
              pl != "álbum" && pl != "album" && pl != "ep" && pl != "single" && !Regex("^\\d{4}$").matches(p)
            }
            if (nonTypeNonYear.isNotEmpty()) {
              artist = nonTypeNonYear.joinToString(", ")
            }
          }
        }
      }
      if (artist.isEmpty() && col1Full.isNotEmpty()) {
        artist = col1Full.split("•").map { it.trim() }.firstOrNull { p ->
          val pl = p.lowercase()
          p.isNotEmpty() && pl != "álbum" && pl != "album" && pl != "ep" && pl != "single" && !Regex("^\\d{4}$").matches(p)
        } ?: col1Full
      }

      val thumbs = item.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
      val coverUrl = pickBestInnerTubeThumbUrl(thumbs)
      val rankText = extractInnerTubeRunsText(item.optJSONObject("customIndexColumn")?.optJSONObject("musicCustomIndexColumnRenderer")?.optJSONObject("text"))
      val rankNum = rankText.toIntOrNull() ?: fallbackRank

      return JSONObject().apply {
        put("browseId", navBrowseId)
        put("title", title)
        put("artist", artist.ifEmpty { "Artista" })
        put("albumType", albumType)
        put("year", year)
        put("subtitle", col1Full)
        put("coverUrl", coverUrl)
        put("rank", rankNum)
      }
    }

    @JavascriptInterface
    fun fetchTopAlbumsAsync(callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = ytTopAlbumsCache["BR"]
        if (cached != null && (now - cached.first) < 30 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeTopAlbumsLoaded) { window.onYouTubeTopAlbumsLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()
        try {
          val root = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", "FEmusic_charts") })
          if (root != null) {
            val carousels = mutableListOf<JSONObject>()
            findMusicObjectsByKey(root, "musicCarouselShelfRenderer", carousels)
            var albumCarousel: JSONObject? = null
            for (c in carousels) {
              val hTitle = extractInnerTubeRunsText(
                  c.optJSONObject("header")?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("title")
              ).lowercase()
              if (hTitle.contains("álbun") || hTitle.contains("album") || hTitle.contains("albun")) {
                albumCarousel = c
                break
              }
            }
            if (albumCarousel == null) {
              // Fallback: pick first carousel containing MPREb_ items
              for (c in carousels) {
                val contents = c.optJSONArray("contents") ?: continue
                for (i in 0 until contents.length()) {
                  val item = contents.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                  val bid = item.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                  if (bid.startsWith("MPREb_")) {
                    albumCarousel = c
                    break
                  }
                }
                if (albumCarousel != null) break
              }
            }
            val contents = albumCarousel?.optJSONArray("contents")
            if (contents != null) {
              for (i in 0 until contents.length()) {
                val item = contents.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                val parsed = parseAlbumListItemRenderer(item, outArr.length() + 1) ?: continue
                val bid = parsed.optString("browseId")
                if (bid.isNotEmpty() && !seenIds.contains(bid)) {
                  seenIds.add(bid)
                  outArr.put(parsed)
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWaveAlbums", "Error fetching top albums: ${e.message}")
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0) {
          ytTopAlbumsCache["BR"] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeTopAlbumsLoaded) { window.onYouTubeTopAlbumsLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    private fun parseYouTubeMusicChartSongItem(tr: JSONObject, fallbackRank: Int = 0): JSONObject? {
      val playWatch = tr.optJSONObject("overlay")
          ?.optJSONObject("musicItemThumbnailOverlayRenderer")
          ?.optJSONObject("content")
          ?.optJSONObject("musicPlayButtonRenderer")
          ?.optJSONObject("playNavigationEndpoint")
          ?.optJSONObject("watchEndpoint")
      val flexCols = tr.optJSONArray("flexColumns")
      val col0TextObj = flexCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
      val col0NavWatch = col0TextObj?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")

      val videoId = tr.optJSONObject("playlistItemData")?.optString("videoId")?.takeIf { it.isNotEmpty() }
          ?: playWatch?.optString("videoId")?.takeIf { it.isNotEmpty() }
          ?: col0NavWatch?.optString("videoId")?.takeIf { it.isNotEmpty() }
          ?: tr.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")?.optString("videoId")?.takeIf { it.isNotEmpty() }
          ?: ""
      if (videoId.length != 11) return null

      val title = extractInnerTubeRunsText(col0TextObj).ifEmpty {
        extractInnerTubeRunsText(tr.optJSONObject("title"))
      }
      if (title.isEmpty()) return null

      val videoType = playWatch
          ?.optJSONObject("watchEndpointMusicSupportedConfigs")
          ?.optJSONObject("watchEndpointMusicConfig")
          ?.optString("musicVideoType")
          ?.takeIf { it.isNotEmpty() }
          ?: col0NavWatch
              ?.optJSONObject("watchEndpointMusicSupportedConfigs")
              ?.optJSONObject("watchEndpointMusicConfig")
              ?.optString("musicVideoType")
          ?: ""

      val col1Obj = flexCols?.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
      val col1Runs = col1Obj?.optJSONArray("runs") ?: tr.optJSONObject("subtitle")?.optJSONArray("runs")
      var artist = ""
      var durSecs = 0
      val fallbackArtists = mutableListOf<String>()
      if (col1Runs != null) {
        for (i in 0 until col1Runs.length()) {
          val r = col1Runs.optJSONObject(i) ?: continue
          val txt = r.optString("text", "").trim()
          if (txt.isEmpty() || txt == "•" || txt == "·" || txt == "-") continue
          val tl = txt.lowercase()
          if (tl == "música" || tl == "musica" || tl == "song" || tl == "vídeo" || tl == "video" || tl == "ep" || tl == "single" || tl == "álbum" || tl == "album") continue
          if (Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$").matches(txt)) {
            if (durSecs == 0) durSecs = parseHumanDurationToSeconds(txt)
            continue
          }
          if (tl.contains("tocou") || tl.contains("plays") || tl.contains("visualiza") || tl.contains("views") || tl.contains("ouvintes")) {
            continue
          }
          val browseId = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
          if (browseId.startsWith("MPREb_")) continue
          if (browseId.startsWith("UC")) {
            artist = if (artist.isEmpty()) txt else "$artist, $txt"
            continue
          }
          fallbackArtists.add(txt)
        }
      }
      if (artist.isEmpty() && fallbackArtists.isNotEmpty()) {
        artist = fallbackArtists.first()
      }
      if (durSecs == 0) {
        val fixedCols = tr.optJSONArray("fixedColumns")
        val durText = extractInnerTubeRunsText(fixedCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")?.optJSONObject("text"))
        durSecs = parseHumanDurationToSeconds(durText)
      }

      val thumbs = tr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
          ?: tr.optJSONObject("thumbnailRenderer")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
      val thumbUrl = pickBestInnerTubeThumbUrl(thumbs).ifEmpty { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }
      val rankText = extractInnerTubeRunsText(tr.optJSONObject("customIndexColumn")?.optJSONObject("musicCustomIndexColumnRenderer")?.optJSONObject("text"))
      val rankNum = rankText.toIntOrNull() ?: fallbackRank
      val isAtv = videoType == "MUSIC_VIDEO_TYPE_ATV" || (!videoType.contains("OMV") && !videoType.contains("UGC") && videoType.isNotEmpty())

      return JSONObject().apply {
        put("videoId", videoId)
        put("title", title)
        put("channelTitle", artist.ifEmpty { "Artista" })
        put("artist", artist.ifEmpty { "Artista" })
        put("thumbnailUrl", thumbUrl)
        put("coverUrl", thumbUrl)
        put("duration", durSecs)
        put("rank", rankNum)
        put("musicVideoType", videoType)
        put("isAudioTrack", isAtv || videoType.isEmpty())
        put("source", "Em alta")
      }
    }

    @JavascriptInterface
    fun fetchYouTubeChartsSongsAsync(forceFresh: Boolean, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = ytChartsSongsCache["BR"]
        if (!forceFresh && cached != null && (now - cached.first) < 30 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeChartsSongsLoaded) { window.onYouTubeChartsSongsLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()

        fun addParsedTrack(parsed: JSONObject?) {
          if (parsed == null || outArr.length() >= 30) return
          val vid = parsed.optString("videoId")
          if (vid.length == 11 && !seenIds.contains(vid)) {
            seenIds.add(vid)
            outArr.put(parsed)
          }
        }

        try {
          val root = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", "FEmusic_charts") })
          if (root != null) {
            val carousels = mutableListOf<JSONObject>()
            findMusicObjectsByKey(root, "musicCarouselShelfRenderer", carousels)

            val chartPlaylistCandidates = mutableListOf<Pair<Int, String>>()
            val songShelves = mutableListOf<JSONObject>()
            val videoShelves = mutableListOf<JSONObject>()

            for (c in carousels) {
              val hTitle = extractInnerTubeRunsText(
                  c.optJSONObject("header")?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("title")
              ).lowercase()
              if (hTitle.contains("álbun") || hTitle.contains("album") || hTitle.contains("albun") || hTitle.contains("artista") || hTitle.contains("artist")) {
                continue
              }
              if (hTitle.contains("música") || hTitle.contains("musica") || hTitle.contains("song") || hTitle.contains("top 100") || hTitle.contains("em alta") || hTitle.contains("trending")) {
                songShelves.add(c)
              } else if (hTitle.contains("vídeo") || hTitle.contains("video")) {
                videoShelves.add(c)
              }

              // Coleta playlists oficiais dos charts (ex.: Top 100 músicas Brasil / Em alta Brasil)
              val contents = c.optJSONArray("contents") ?: continue
              for (i in 0 until contents.length()) {
                val twoRow = contents.optJSONObject(i)?.optJSONObject("musicTwoRowItemRenderer")
                val listItem = contents.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer")
                val navObj = twoRow?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                    ?: listItem?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                val bid = navObj?.optString("browseId") ?: ""
                if (bid.startsWith("VL")) {
                  val pTitle = (if (twoRow != null) extractInnerTubeRunsText(twoRow.optJSONObject("title"))
                  else extractInnerTubeRunsText(listItem?.optJSONArray("flexColumns")?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))).lowercase()
                  var score = 0
                  if (pTitle.contains("brasil") || pTitle.contains("brazil")) score += 10
                  if (pTitle.contains("top 100") || pTitle.contains("top songs") || pTitle.contains("músicas") || pTitle.contains("musicas")) score += 8
                  if (pTitle.contains("em alta") || pTitle.contains("trending") || pTitle.contains("daily") || pTitle.contains("diário")) score += 6
                  if (pTitle.contains("vídeo") || pTitle.contains("video")) score -= 2
                  if (score > 0) chartPlaylistCandidates.add(score to bid)
                }
              }
            }

            // 1. Primeiro extrai músicas diretas das prateleiras de músicas/trending do FEmusic_charts
            for (shelf in songShelves) {
              val contents = shelf.optJSONArray("contents") ?: continue
              for (i in 0 until contents.length()) {
                val obj = contents.optJSONObject(i) ?: continue
                val tr = obj.optJSONObject("musicResponsiveListItemRenderer") ?: obj.optJSONObject("musicTwoRowItemRenderer") ?: continue
                addParsedTrack(parseYouTubeMusicChartSongItem(tr, outArr.length() + 1))
              }
            }

            // 2. Se vierem poucas faixas diretas, abre a playlist oficial de chart do Brasil (VL...)
            if (outArr.length() < 15 && chartPlaylistCandidates.isNotEmpty()) {
              val bestPlaylistId = chartPlaylistCandidates.sortedByDescending { it.first }.first().second
              val plRoot = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", bestPlaylistId) })
              if (plRoot != null) {
                val plItems = mutableListOf<JSONObject>()
                findMusicObjectsByKey(plRoot, "musicResponsiveListItemRenderer", plItems)
                for (tr in plItems) {
                  if (outArr.length() >= 30) break
                  addParsedTrack(parseYouTubeMusicChartSongItem(tr, outArr.length() + 1))
                }
              }
            }

            // 3. Complementa com videoclipes em alta do FEmusic_charts se ainda tiver poucas faixas
            if (outArr.length() < 10) {
              for (shelf in videoShelves) {
                val contents = shelf.optJSONArray("contents") ?: continue
                for (i in 0 until contents.length()) {
                  val obj = contents.optJSONObject(i) ?: continue
                  val tr = obj.optJSONObject("musicResponsiveListItemRenderer") ?: obj.optJSONObject("musicTwoRowItemRenderer") ?: continue
                  addParsedTrack(parseYouTubeMusicChartSongItem(tr, outArr.length() + 1))
                }
              }
            }
          }

          // 4. Fallback final dentro do próprio YouTube Music (filtro oficial de músicas)
          if (outArr.length() == 0) {
            val fallbackRoot = postYouTubeMusicInnerTube(
                "search",
                JSONObject().apply {
                  put("query", "Top 100 Brasil")
                  put("params", "EgWKAQIIAWoKEAMQBBAJEAoQBQ%3D%3D")
                })
            if (fallbackRoot != null) {
              val fbItems = mutableListOf<JSONObject>()
              findMusicObjectsByKey(fallbackRoot, "musicResponsiveListItemRenderer", fbItems)
              for (tr in fbItems) {
                if (outArr.length() >= 24) break
                addParsedTrack(parseYouTubeMusicChartSongItem(tr, outArr.length() + 1))
              }
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWaveCharts", "Error fetching YouTube Music charts: ${e.message}")
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0) {
          ytChartsSongsCache["BR"] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeChartsSongsLoaded) { window.onYouTubeChartsSongsLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    private fun parseYouTubeMusicPlaylistItem(item: JSONObject, sourceTag: String, fallbackRank: Int = 0): JSONObject? {
      val navObj = item.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
          ?: item.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)
              ?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
      var browseId = navObj?.optString("browseId")?.trim() ?: ""
      if (browseId.isEmpty()) {
        val playWatch = item.optJSONObject("thumbnailOverlay")
            ?.optJSONObject("musicItemThumbnailOverlayRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("musicPlayButtonRenderer")
            ?.optJSONObject("playNavigationEndpoint")
            ?.optJSONObject("watchPlaylistEndpoint")
        val pid = playWatch?.optString("playlistId")?.trim() ?: ""
        if (pid.startsWith("PL") || pid.startsWith("RDCLAK")) {
          browseId = "VL$pid"
        }
      }
      if (!browseId.startsWith("VL")) return null
      val rawPid = browseId.removePrefix("VL")
      if (rawPid.startsWith("RDAM") || rawPid.startsWith("RDAT") || rawPid.startsWith("RDEM") ||
          rawPid.startsWith("RDTMAK") || rawPid == "LM" || rawPid == "SE" || rawPid == "LL") {
        return null
      }

      val isListItem = item.has("flexColumns")
      val title = if (isListItem) {
        extractInnerTubeRunsText(
            item.optJSONArray("flexColumns")?.optJSONObject(0)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
        ).trim()
      } else {
        extractInnerTubeRunsText(item.optJSONObject("title")).trim()
      }
      if (title.isEmpty()) return null
      val titleLower = title.lowercase()
      if (titleLower.contains("músicas curtidas") || titleLower.contains("liked music") ||
          titleLower.contains("episódios para mais tarde") || titleLower.contains("novos episódios") ||
          titleLower.contains("podcasts") || titleLower.contains("audiolivro")) {
        return null
      }

      val subtitle = if (isListItem) {
        extractInnerTubeRunsText(
            item.optJSONArray("flexColumns")?.optJSONObject(1)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
        ).trim()
      } else {
        extractInnerTubeRunsText(item.optJSONObject("subtitle")).trim()
      }

      val thumbs = (item.optJSONObject("thumbnailRenderer") ?: item.optJSONObject("thumbnail"))
          ?.optJSONObject("musicThumbnailRenderer")
          ?.optJSONObject("thumbnail")
          ?.optJSONArray("thumbnails")
      val coverUrl = pickBestInnerTubeThumbUrl(thumbs)
      if (coverUrl.isEmpty()) return null

      val subtitleLower = subtitle.lowercase()
      val isOfficial = rawPid.startsWith("RDCLAK") || subtitleLower.contains("youtube music")
      var artistLabel = "Playlist em destaque"
      if (subtitle.isNotEmpty()) {
        val parts = subtitle.split("•").map { it.trim() }.filter { p ->
          val pl = p.lowercase()
          p.isNotEmpty() && pl != "playlist" && !pl.contains("youtube music") &&
              !pl.contains("visualiza") && !pl.contains("views") &&
              !pl.contains("faixa") && !pl.contains("música") && !pl.contains("song")
        }
        if (parts.isNotEmpty()) {
          artistLabel = parts.first().take(42)
        }
      }
      val cleanSubtitle = subtitle
          .replace(Regex("(?i)\\byoutube music\\b"), "")
          .replace(Regex("\\s*•\\s*•\\s*"), " • ")
          .trim(' ', '•', '·', '-')

      return JSONObject().apply {
        put("browseId", browseId)
        put("playlistId", rawPid)
        put("title", title)
        put("artist", artistLabel)
        put("subtitle", cleanSubtitle.ifEmpty { if (isOfficial) "Playlist oficial" else "Playlist em destaque" })
        put("albumType", "Playlist")
        put("isPlaylist", true)
        put("isOfficial", isOfficial)
        put("coverUrl", coverUrl)
        put("rank", fallbackRank)
        put("source", sourceTag)
      }
    }

    @JavascriptInterface
    fun fetchYouTubeTopPlaylistsAsync(forceFresh: Boolean, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = ytTopPlaylistsCache["BR"]
        if (!forceFresh && cached != null && (now - cached.first) < 30 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeTopPlaylistsLoaded) { window.onYouTubeTopPlaylistsLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()
        val seenTitles = mutableSetOf<String>()

        fun addPlaylist(obj: JSONObject?) {
          if (obj == null || outArr.length() >= 20) return
          val bid = obj.optString("browseId")
          val tKey = obj.optString("title").lowercase().replace(Regex("[^a-z0-9]"), "")
          if (bid.isEmpty() || seenIds.contains(bid) || (tKey.isNotEmpty() && seenTitles.contains(tKey))) return
          seenIds.add(bid)
          if (tKey.isNotEmpty()) seenTitles.add(tKey)
          obj.put("rank", outArr.length() + 1)
          outArr.put(obj)
        }

        fun collectFromRoot(root: JSONObject?, sourceTag: String, skipSections: List<String> = emptyList()) {
          if (root == null) return
          val carousels = mutableListOf<JSONObject>()
          findMusicObjectsByKey(root, "musicCarouselShelfRenderer", carousels)
          for (c in carousels) {
            val hTitle = extractInnerTubeRunsText(
                c.optJSONObject("header")?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("title")
            ).lowercase()
            if (skipSections.any { hTitle.contains(it) }) continue
            val contents = c.optJSONArray("contents") ?: continue
            for (i in 0 until contents.length()) {
              if (outArr.length() >= 20) break
              val entry = contents.optJSONObject(i) ?: continue
              val renderer = entry.optJSONObject("musicTwoRowItemRenderer")
                  ?: entry.optJSONObject("musicResponsiveListItemRenderer") ?: continue
              addPlaylist(parseYouTubeMusicPlaylistItem(renderer, sourceTag, outArr.length() + 1))
            }
          }
        }

        try {
          // 1. Playlists oficiais em alta dos Charts Brasil (Top 100 Brasil, Em alta, etc.)
          val chartsRoot = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", "FEmusic_charts") })
          collectFromRoot(chartsRoot, "Charts BR", listOf("álbun", "albun", "album", "artista", "artist"))

          // 2. Playlists editoriais em destaque da página inicial do Brasil
          if (outArr.length() < 16) {
            val homeRoot = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", "FEmusic_home") })
            collectFromRoot(homeRoot, "Em destaque", listOf("álbun", "albun", "album", "vídeo", "video", "podcast", "episódio"))
          }

          // 3. Busca filtrada por playlists em destaque no Brasil caso ainda falte volume
          if (outArr.length() < 12) {
            val fallbackQueries = listOf("Brasil hits", "Top Brasil")
            for (q in fallbackQueries) {
              if (outArr.length() >= 18) break
              val searchRoot = postYouTubeMusicInnerTube(
                  "search",
                  JSONObject().apply {
                    put("query", q)
                    put("params", "EgeKAQQoADgBagwQDhAKEAMQBBAJEAU%3D")
                  })
              if (searchRoot != null) {
                val listItems = mutableListOf<JSONObject>()
                findMusicObjectsByKey(searchRoot, "musicResponsiveListItemRenderer", listItems)
                for (tr in listItems) {
                  if (outArr.length() >= 20) break
                  addPlaylist(parseYouTubeMusicPlaylistItem(tr, "Em destaque", outArr.length() + 1))
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWavePlaylists", "Error fetching YouTube Music top playlists: ${e.message}")
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0) {
          ytTopPlaylistsCache["BR"] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeTopPlaylistsLoaded) { window.onYouTubeTopPlaylistsLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun fetchYouTubeGlobalTopPlaylistsAsync(forceFresh: Boolean, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = ytTopPlaylistsCache["GLOBAL"]
        if (!forceFresh && cached != null && (now - cached.first) < 30 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeGlobalTopPlaylistsLoaded) { window.onYouTubeGlobalTopPlaylistsLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()
        val seenTitles = mutableSetOf<String>()
        val brNoise = listOf("brasil", "brazil", "sertanejo", "pagode", "forró", "forro", "piseiro", "funk br", "funk carioca", "mpb")

        fun addPlaylist(obj: JSONObject?, allowBr: Boolean = false) {
          if (obj == null || outArr.length() >= 20) return
          val bid = obj.optString("browseId")
          val titleLower = obj.optString("title").lowercase()
          val tKey = titleLower.replace(Regex("[^a-z0-9]"), "")
          if (!allowBr && brNoise.any { titleLower.contains(it) }) return
          if (bid.isEmpty() || seenIds.contains(bid) || (tKey.isNotEmpty() && seenTitles.contains(tKey))) return
          seenIds.add(bid)
          if (tKey.isNotEmpty()) seenTitles.add(tKey)
          obj.put("rank", outArr.length() + 1)
          outArr.put(obj)
        }

        fun collectFromRoot(root: JSONObject?, sourceTag: String, skipSections: List<String> = emptyList()) {
          if (root == null) return
          val carousels = mutableListOf<JSONObject>()
          findMusicObjectsByKey(root, "musicCarouselShelfRenderer", carousels)
          for (c in carousels) {
            val hTitle = extractInnerTubeRunsText(
                c.optJSONObject("header")?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("title")
            ).lowercase()
            if (skipSections.any { hTitle.contains(it) }) continue
            val contents = c.optJSONArray("contents") ?: continue
            for (i in 0 until contents.length()) {
              if (outArr.length() >= 20) break
              val entry = contents.optJSONObject(i) ?: continue
              val renderer = entry.optJSONObject("musicTwoRowItemRenderer")
                  ?: entry.optJSONObject("musicResponsiveListItemRenderer") ?: continue
              addPlaylist(parseYouTubeMusicPlaylistItem(renderer, sourceTag, outArr.length() + 1))
            }
          }
        }

        try {
          // 1. Charts Globais (ZZ = Mundial)
          val globalChartsRoot = postYouTubeMusicInnerTube(
              "browse",
              JSONObject().apply { put("browseId", "FEmusic_charts") },
              hl = "pt",
              gl = "ZZ")
          collectFromRoot(globalChartsRoot, "Top Mundial", listOf("álbun", "albun", "album", "artista", "artist"))

          // 2. Playlists internacionais em destaque (US / Global Hits)
          if (outArr.length() < 16) {
            val globalHomeRoot = postYouTubeMusicInnerTube(
                "browse",
                JSONObject().apply { put("browseId", "FEmusic_home") },
                hl = "en",
                gl = "US")
            collectFromRoot(globalHomeRoot, "Mundial", listOf("álbun", "albun", "album", "video", "vídeo", "podcast", "episode", "episódio"))
          }

          // 3. Fallback filtrado por playlists globais caso falte volume
          if (outArr.length() < 12) {
            val fallbackQueries = listOf("Global Top 100", "Today's Biggest Hits", "Top Pop Hits")
            for (q in fallbackQueries) {
              if (outArr.length() >= 18) break
              val searchRoot = postYouTubeMusicInnerTube(
                  "search",
                  JSONObject().apply {
                    put("query", q)
                    put("params", "EgeKAQQoADgBagwQDhAKEAMQBBAJEAU%3D")
                  },
                  hl = "en",
                  gl = "US")
              if (searchRoot != null) {
                val listItems = mutableListOf<JSONObject>()
                findMusicObjectsByKey(searchRoot, "musicResponsiveListItemRenderer", listItems)
                for (tr in listItems) {
                  if (outArr.length() >= 20) break
                  addPlaylist(parseYouTubeMusicPlaylistItem(tr, "Mundial", outArr.length() + 1))
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWavePlaylists", "Error fetching global top playlists: ${e.message}")
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0) {
          ytTopPlaylistsCache["GLOBAL"] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeGlobalTopPlaylistsLoaded) { window.onYouTubeGlobalTopPlaylistsLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun searchYouTubeAlbumsAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val cacheKey = cleanQuery.lowercase()
        val now = System.currentTimeMillis()
        val cached = if (cacheKey.length >= 2) ytAlbumSearchCache[cacheKey] else null
        if (cached != null && (now - cached.first) < 15 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeAlbumsSearchLoaded) { window.onYouTubeAlbumsSearchLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()
        if (cleanQuery.length >= 2) {
          try {
            val root = postYouTubeMusicInnerTube(
                "search",
                JSONObject().apply {
                  put("query", cleanQuery)
                  put("params", "EgWKAQIYAWoMEAMQBBAJEAoQBRAV")
                })
            if (root != null) {
              val items = mutableListOf<JSONObject>()
              findMusicObjectsByKey(root, "musicResponsiveListItemRenderer", items)
              for (item in items) {
                val parsed = parseAlbumListItemRenderer(item, outArr.length() + 1) ?: continue
                val bid = parsed.optString("browseId")
                if (bid.isNotEmpty() && !seenIds.contains(bid)) {
                  seenIds.add(bid)
                  outArr.put(parsed)
                }
              }
            }
          } catch (e: Exception) {
            Log.w("SoundWaveAlbums", "Error searching albums: ${e.message}")
          }
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0 && cacheKey.length >= 2) {
          if (ytAlbumSearchCache.size > 100) ytAlbumSearchCache.clear()
          ytAlbumSearchCache[cacheKey] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeAlbumsSearchLoaded) { window.onYouTubeAlbumsSearchLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    private fun isGenericCompilationRelease(title: String, artist: String): Boolean {
      val combined = normalizeArtistCollabText("$title $artist")
      val blockedTerms = listOf(
          "as melhores", "melhores do", "melhores de", "melhores 20",
          "various artists", "varios artistas", "coletanea", "compilacao",
          "greatest hits", "best of", "super hits", "mega hits", "ultra hits",
          "top 100", "top 50", "hits 202", "sucessos 202", "playlist",
          "karaoke", "tribute", "tributo", "lullaby", "piano cover",
          "8 bit", "ringtone", "instrumental version", "sped up", "slowed",
          "acapella", "commentary", "soundtrack", "trilha sonora",
          "churrasco", "verao 20", "carnaval 20", "reveillon", "festa junina"
      )
      if (blockedTerms.any { combined.contains(it) }) return true
      val artNorm = normalizeArtistCollabText(artist)
      if (artNorm == "various artists" || artNorm == "varios artistas") return true
      return false
    }

    private fun parseWeeklyNewReleaseItem(
        twoRow: JSONObject,
        regionTag: String,
        defaultType: String = ""
    ): JSONObject? {
      val browseId = twoRow.optJSONObject("navigationEndpoint")
          ?.optJSONObject("browseEndpoint")
          ?.optString("browseId")
          ?.trim() ?: ""
      if (!browseId.startsWith("MPREb_")) return null

      val title = extractInnerTubeRunsText(twoRow.optJSONObject("title")).trim()
      if (title.isEmpty()) return null

      val subtitleObj = twoRow.optJSONObject("subtitle")
      val subtitleFull = extractInnerTubeRunsText(subtitleObj).trim()
      val subRuns = subtitleObj?.optJSONArray("runs")

      var artist = ""
      var year = ""
      var albumType = defaultType.ifEmpty { "Lançamento" }
      val extraNames = mutableListOf<String>()
      if (subRuns != null) {
        for (i in 0 until subRuns.length()) {
          val r = subRuns.optJSONObject(i) ?: continue
          val txt = r.optString("text", "").trim()
          if (txt.isEmpty() || txt == "•" || txt == "·" || txt == "-") continue
          val tl = txt.lowercase()
          if (tl == "álbum" || tl == "album") {
            albumType = "Álbum"
            continue
          }
          if (tl == "ep") {
            albumType = "EP"
            continue
          }
          if (tl == "single") {
            albumType = "Single"
            continue
          }
          if (Regex("^\\d{4}$").matches(txt)) {
            year = txt
            continue
          }
          extraNames.add(txt)
        }
      }
      if (extraNames.isNotEmpty()) {
        artist = extraNames.joinToString(", ")
      } else if (subtitleFull.isNotEmpty()) {
        val parts = subtitleFull.split("•").map { it.trim() }.filter { p ->
          val pl = p.lowercase()
          p.isNotEmpty() && pl != "álbum" && pl != "album" && pl != "ep" && pl != "single" && !Regex("^\\d{4}$").matches(p)
        }
        if (parts.isNotEmpty()) artist = parts.joinToString(", ")
      }
      if (artist.isEmpty()) artist = "Artista"
      if (isGenericCompilationRelease(title, artist)) return null

      val thumbs = (twoRow.optJSONObject("thumbnailRenderer") ?: twoRow.optJSONObject("thumbnail"))
          ?.optJSONObject("musicThumbnailRenderer")
          ?.optJSONObject("thumbnail")
          ?.optJSONArray("thumbnails")
      val coverUrl = pickBestInnerTubeThumbUrl(thumbs)
      if (coverUrl.isEmpty()) return null

      return JSONObject().apply {
        put("browseId", browseId)
        put("title", title)
        put("artist", artist)
        put("albumType", albumType)
        put("year", year)
        put("region", regionTag)
        put("subtitle", listOf(albumType, artist).filter { it.isNotEmpty() }.joinToString(" • "))
        put("coverUrl", coverUrl)
        put("source", "ytmusic")
        put("isWeeklyRelease", true)
      }
    }

    @JavascriptInterface
    fun fetchYouTubeWeeklyNewReleasesAsync(forceFresh: Boolean, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = ytWeeklyReleasesCache["WEEKLY"]
        if (!forceFresh && cached != null && (now - cached.first) < 30 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeWeeklyNewReleasesLoaded) { window.onYouTubeWeeklyNewReleasesLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val brList = mutableListOf<JSONObject>()
        val globalList = mutableListOf<JSONObject>()
        val seenIds = mutableSetOf<String>()
        val seenKeys = mutableSetOf<String>()

        fun tryAdd(target: MutableList<JSONObject>, limit: Int, item: JSONObject?) {
          if (item == null || target.size >= limit) return
          val bid = item.optString("browseId")
          val tKey = normalizeArtistCollabText("${item.optString("artist")} ${item.optString("title")}")
          if (bid.isEmpty() || seenIds.contains(bid) || (tKey.isNotEmpty() && seenKeys.contains(tKey))) return
          seenIds.add(bid)
          if (tKey.isNotEmpty()) seenKeys.add(tKey)
          target.add(item)
        }

        fun collectReleases(root: JSONObject?, target: MutableList<JSONObject>, limit: Int, regionTag: String, onlyReleaseShelves: Boolean) {
          if (root == null) return
          if (onlyReleaseShelves) {
            val carousels = mutableListOf<JSONObject>()
            findMusicObjectsByKey(root, "musicCarouselShelfRenderer", carousels)
            for (c in carousels) {
              val hTitle = extractInnerTubeRunsText(
                  c.optJSONObject("header")?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("title")
              ).lowercase()
              val isReleaseShelf = hTitle.contains("lançamento") || hTitle.contains("lancamento") ||
                  hTitle.contains("new release") || hTitle.contains("novo") ||
                  hTitle.contains("single") || hTitle.contains("álbun") || hTitle.contains("album")
              if (!isReleaseShelf) continue
              if (hTitle.contains("vídeo") || hTitle.contains("video") || hTitle.contains("podcast")) continue
              val contents = c.optJSONArray("contents") ?: continue
              for (i in 0 until contents.length()) {
                if (target.size >= limit) break
                val entry = contents.optJSONObject(i) ?: continue
                val twoRow = entry.optJSONObject("musicTwoRowItemRenderer") ?: continue
                tryAdd(target, limit, parseWeeklyNewReleaseItem(twoRow, regionTag))
              }
            }
          } else {
            val twoRows = mutableListOf<JSONObject>()
            findMusicObjectsByKey(root, "musicTwoRowItemRenderer", twoRows)
            for (tr in twoRows) {
              if (target.size >= limit) break
              tryAdd(target, limit, parseWeeklyNewReleaseItem(tr, regionTag))
            }
          }
        }

        try {
          val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

          // 1. Novos álbuns e singles oficiais no Brasil
          val brAlbumsRoot = postYouTubeMusicInnerTube(
              "browse",
              JSONObject().apply { put("browseId", "FEmusic_new_releases_albums") },
              hl = "pt",
              gl = "BR")
          collectReleases(brAlbumsRoot, brList, 18, "Brasil", onlyReleaseShelves = false)

          // 2. Hub de Novos Lançamentos no Brasil (complemento de singles/EPs)
          if (brList.size < 14) {
            val brHubRoot = postYouTubeMusicInnerTube(
                "browse",
                JSONObject().apply { put("browseId", "FEmusic_new_releases") },
                hl = "pt",
                gl = "BR")
            collectReleases(brHubRoot, brList, 18, "Brasil", onlyReleaseShelves = true)
          }

          // 3. Novos álbuns e singles internacionais / globais
          val globalAlbumsRoot = postYouTubeMusicInnerTube(
              "browse",
              JSONObject().apply { put("browseId", "FEmusic_new_releases_albums") },
              hl = "en",
              gl = "US")
          collectReleases(globalAlbumsRoot, globalList, 14, "Mundial", onlyReleaseShelves = false)

          if (globalList.size < 10) {
            val globalHubRoot = postYouTubeMusicInnerTube(
                "browse",
                JSONObject().apply { put("browseId", "FEmusic_new_releases") },
                hl = "en",
                gl = "US")
            collectReleases(globalHubRoot, globalList, 14, "Mundial", onlyReleaseShelves = true)
          }

          // 4. Fallback via busca se algum lado vier vazio
          if (brList.size < 8) {
            val searchRoot = postYouTubeMusicInnerTube(
                "search",
                JSONObject().apply {
                  put("query", "lançamentos brasil $currentYear")
                  put("params", "EgWKAQIYAWoKEAMQBBAJEAoQBQ%3D%3D")
                },
                hl = "pt",
                gl = "BR")
            collectReleases(searchRoot, brList, 16, "Brasil", onlyReleaseShelves = false)
          }
          if (globalList.size < 6) {
            val searchRoot = postYouTubeMusicInnerTube(
                "search",
                JSONObject().apply {
                  put("query", "new music friday $currentYear")
                  put("params", "EgWKAQIYAWoKEAMQBBAJEAoQBQ%3D%3D")
                },
                hl = "en",
                gl = "US")
            collectReleases(searchRoot, globalList, 12, "Mundial", onlyReleaseShelves = false)
          }
        } catch (e: Exception) {
          Log.w("SoundWaveWeekly", "Error fetching weekly new releases: ${e.message}")
        }

        // Intercala Brasil e Mundial para descoberta equilibrada
        val outArr = org.json.JSONArray()
        var iBr = 0
        var iGl = 0
        while ((iBr < brList.size || iGl < globalList.size) && outArr.length() < 30) {
          if (iBr < brList.size) outArr.put(brList[iBr++])
          if (iBr < brList.size && outArr.length() < 30) outArr.put(brList[iBr++])
          if (iGl < globalList.size && outArr.length() < 30) outArr.put(globalList[iGl++])
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0) {
          ytWeeklyReleasesCache["WEEKLY"] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeWeeklyNewReleasesLoaded) { window.onYouTubeWeeklyNewReleasesLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    private fun normalizeArtistCollabText(s: String): String {
      val decomposed = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
      val withoutMarks = Regex("\\p{InCombiningDiacriticalMarks}+").replace(decomposed, "")
      return withoutMarks
          .lowercase()
          .replace(Regex("[^a-z0-9\\s]"), " ")
          .replace(Regex("\\s+"), " ")
          .trim()
    }

    private fun isMatchingArtistName(queryNorm: String, candidateName: String): Boolean {
      val candNorm = normalizeArtistCollabText(candidateName)
      if (queryNorm.length < 2 || candNorm.length < 2) return false
      if (candNorm == queryNorm) return true
      if (queryNorm.length >= 4 && (candNorm.startsWith("$queryNorm ") || candNorm.endsWith(" $queryNorm"))) {
        return true
      }
      val qTokens = queryNorm.split(" ").filter { it.length >= 2 }
      val cTokens = candNorm.split(" ").filter { it.length >= 2 }
      if (qTokens.isNotEmpty() && cTokens.isNotEmpty() && qTokens.size == cTokens.size) {
        return qTokens.all { qt -> cTokens.contains(qt) }
      }
      return false
    }

    private fun parseTwoRowCollabAlbumItem(
        twoRow: JSONObject,
        defaultArtist: String = "Artista",
        typeOverride: String = ""
    ): JSONObject? {
      val browseId = twoRow.optJSONObject("navigationEndpoint")
          ?.optJSONObject("browseEndpoint")
          ?.optString("browseId")
          ?.trim() ?: ""
      if (!browseId.startsWith("MPREb_")) return null

      val title = extractInnerTubeRunsText(twoRow.optJSONObject("title")).trim()
      if (title.isEmpty()) return null

      val subtitleObj = twoRow.optJSONObject("subtitle")
      val subtitleFull = extractInnerTubeRunsText(subtitleObj).trim()
      val subRuns = subtitleObj?.optJSONArray("runs")

      var artist = ""
      var year = ""
      var albumType = typeOverride.ifEmpty { "Álbum" }
      val extraNames = mutableListOf<String>()
      if (subRuns != null) {
        for (i in 0 until subRuns.length()) {
          val r = subRuns.optJSONObject(i) ?: continue
          val txt = r.optString("text", "").trim()
          if (txt.isEmpty() || txt == "•" || txt == "·" || txt == "-") continue
          val tl = txt.lowercase()
          if (tl == "álbum" || tl == "album" || tl == "ep" || tl == "single") {
            if (typeOverride.isEmpty()) albumType = txt
            continue
          }
          if (Regex("^\\d{4}$").matches(txt)) {
            year = txt
            continue
          }
          extraNames.add(txt)
        }
      }
      if (extraNames.isNotEmpty()) {
        artist = extraNames.joinToString(", ")
      } else if (subtitleFull.isNotEmpty()) {
        val parts = subtitleFull.split("•").map { it.trim() }.filter { p ->
          val pl = p.lowercase()
          p.isNotEmpty() && pl != "álbum" && pl != "album" && pl != "ep" && pl != "single" && !Regex("^\\d{4}$").matches(p)
        }
        if (parts.isNotEmpty()) artist = parts.joinToString(", ")
      }

      val thumbs = (twoRow.optJSONObject("thumbnailRenderer") ?: twoRow.optJSONObject("thumbnail"))
          ?.optJSONObject("musicThumbnailRenderer")
          ?.optJSONObject("thumbnail")
          ?.optJSONArray("thumbnails")
      val coverUrl = pickBestInnerTubeThumbUrl(thumbs)
      if (coverUrl.isEmpty()) return null

      return JSONObject().apply {
        put("browseId", browseId)
        put("title", title)
        put("artist", artist.ifEmpty { defaultArtist })
        put("albumType", albumType)
        put("year", year)
        put("subtitle", subtitleFull.ifEmpty { "${artist.ifEmpty { defaultArtist }} • $albumType" })
        put("coverUrl", coverUrl)
        put("isCollab", true)
      }
    }

    @JavascriptInterface
    fun searchYouTubeArtistCollabsAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val queryNorm = normalizeArtistCollabText(cleanQuery)
        val now = System.currentTimeMillis()
        val cached = if (queryNorm.length >= 2) ytArtistCollabsCache[queryNorm] else null
        if (cached != null && (now - cached.first) < 15 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeArtistCollabsLoaded) { window.onYouTubeArtistCollabsLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()
        val seenTitles = mutableSetOf<String>()

        fun addCollabAlbum(obj: JSONObject?) {
          if (obj == null || outArr.length() >= 18) return
          val bid = obj.optString("browseId")
          val tKey = normalizeArtistCollabText(obj.optString("title"))
          if (bid.isEmpty() || seenIds.contains(bid) || (tKey.isNotEmpty() && seenTitles.contains(tKey))) return
          seenIds.add(bid)
          if (tKey.isNotEmpty()) seenTitles.add(tKey)
          outArr.put(obj)
        }

        fun hasFeatMarker(text: String): Boolean {
          val tl = " ${text.lowercase()} "
          return tl.contains("feat") ||
              tl.contains("ft.") ||
              tl.contains("part.") ||
              tl.contains("participa") ||
              tl.contains(" & ") ||
              tl.contains(" x ") ||
              tl.contains(" com ") ||
              tl.contains(",")
        }

        if (queryNorm.length >= 2) {
          try {
            var matchedArtistId = ""
            var matchedArtistName = ""

            // 1. Confirma se a busca corresponde a um artista real (Top Result no search geral)
            val mainSearchRoot = postYouTubeMusicInnerTube("search", JSONObject().apply { put("query", cleanQuery) })
            if (mainSearchRoot != null) {
              val cardShelves = mutableListOf<JSONObject>()
              findMusicObjectsByKey(mainSearchRoot, "musicCardShelfRenderer", cardShelves)
              for (cs in cardShelves) {
                val topBrowseId = cs.optJSONObject("title")
                    ?.optJSONArray("runs")?.optJSONObject(0)
                    ?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId")
                    ?: cs.optJSONObject("onTap")?.optJSONObject("browseEndpoint")?.optString("browseId")
                    ?: ""
                val topTitle = extractInnerTubeRunsText(cs.optJSONObject("title")).trim()
                if (topBrowseId.startsWith("UC") && isMatchingArtistName(queryNorm, topTitle)) {
                  matchedArtistId = topBrowseId
                  matchedArtistName = topTitle
                  break
                }
              }

              if (matchedArtistId.isEmpty()) {
                val listItems = mutableListOf<JSONObject>()
                findMusicObjectsByKey(mainSearchRoot, "musicResponsiveListItemRenderer", listItems)
                for (li in listItems) {
                  val bid = li.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                  if (!bid.startsWith("UC")) continue
                  val name = extractInnerTubeRunsText(
                      li.optJSONArray("flexColumns")?.optJSONObject(0)
                          ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
                  ).trim()
                  if (isMatchingArtistName(queryNorm, name)) {
                    matchedArtistId = bid
                    matchedArtistName = name
                    break
                  }
                }
              }
            }

            // Fallback na busca filtrada por Artistas caso o Top Result não tenha trazido o UC
            if (matchedArtistId.isEmpty()) {
              val artistSearchRoot = postYouTubeMusicInnerTube(
                  "search",
                  JSONObject().apply {
                    put("query", cleanQuery)
                    put("params", "EgWKAQIgAWoMEAMQBBAJEAoQBRAV")
                  })
              if (artistSearchRoot != null) {
                val listItems = mutableListOf<JSONObject>()
                findMusicObjectsByKey(artistSearchRoot, "musicResponsiveListItemRenderer", listItems)
                for (li in listItems) {
                  val bid = li.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                  if (!bid.startsWith("UC")) continue
                  val name = extractInnerTubeRunsText(
                      li.optJSONArray("flexColumns")?.optJSONObject(0)
                          ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
                  ).trim()
                  if (isMatchingArtistName(queryNorm, name)) {
                    matchedArtistId = bid
                    matchedArtistName = name
                    break
                  }
                }
              }
            }

            if (matchedArtistId.isNotEmpty()) {
              val artistNorm = normalizeArtistCollabText(matchedArtistName.ifEmpty { cleanQuery })

              // 2. Abre o perfil oficial do artista para pegar "Aparece em" / "Featured on" e feats nos lançamentos
              val artistRoot = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", matchedArtistId) })
              val singleCollabCandidates = mutableListOf<JSONObject>()

              if (artistRoot != null) {
                val carousels = mutableListOf<JSONObject>()
                findMusicObjectsByKey(artistRoot, "musicCarouselShelfRenderer", carousels)

                for (c in carousels) {
                  val hTitle = extractInnerTubeRunsText(
                      c.optJSONObject("header")?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("title")
                  ).lowercase()
                  val contents = c.optJSONArray("contents") ?: continue

                  val isFeaturedShelf = hTitle.contains("aparece") || hTitle.contains("featured") || hTitle.contains("participa")
                  val isReleaseShelf = hTitle.contains("single") || hTitle.contains("álbun") || hTitle.contains("albun") || hTitle.contains("album") || hTitle.contains("ep")

                  if (!isFeaturedShelf && !isReleaseShelf) continue

                  for (i in 0 until contents.length()) {
                    val twoRow = contents.optJSONObject(i)?.optJSONObject("musicTwoRowItemRenderer") ?: continue
                    if (isFeaturedShelf) {
                      addCollabAlbum(parseTwoRowCollabAlbumItem(twoRow, matchedArtistName, "Participação"))
                    } else if (isReleaseShelf) {
                      val itemTitle = extractInnerTubeRunsText(twoRow.optJSONObject("title"))
                      val itemSub = extractInnerTubeRunsText(twoRow.optJSONObject("subtitle"))
                      if (hasFeatMarker(itemTitle) || hasFeatMarker(itemSub)) {
                        parseTwoRowCollabAlbumItem(twoRow, matchedArtistName, "Feat")?.let {
                          singleCollabCandidates.add(it)
                        }
                      }
                    }
                  }
                }
              }

              // 3. Adiciona também lançamentos em feat/parceria do próprio perfil
              for (sc in singleCollabCandidates) {
                addCollabAlbum(sc)
              }

              // 4. Complementa com músicas em feat que apontam para álbuns/singles de outros artistas
              if (outArr.length() < 12) {
                val featRoot = postYouTubeMusicInnerTube(
                    "search",
                    JSONObject().apply {
                      put("query", "${matchedArtistName.ifEmpty { cleanQuery }} feat")
                      put("params", "EgWKAQIIAWoKEAMQBBAJEAoQBQ%3D%3D")
                    })
                if (featRoot != null) {
                  val songItems = mutableListOf<JSONObject>()
                  findMusicObjectsByKey(featRoot, "musicResponsiveListItemRenderer", songItems)
                  for (tr in songItems) {
                    if (outArr.length() >= 18) break
                    val flexCols = tr.optJSONArray("flexColumns")
                    val songTitle = extractInnerTubeRunsText(
                        flexCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
                    ).trim()
                    if (songTitle.isEmpty()) continue

                    val col1Runs = flexCols?.optJSONObject(1)
                        ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")
                        ?.optJSONArray("runs") ?: continue

                    var albBrowseId = ""
                    var albTitle = ""
                    val artistNames = mutableListOf<String>()
                    for (j in 0 until col1Runs.length()) {
                      val r = col1Runs.optJSONObject(j) ?: continue
                      val txt = r.optString("text", "").trim()
                      if (txt.isEmpty() || txt == "•" || txt == "·" || txt == "-") continue
                      val bid = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                      if (bid.startsWith("MPREb_") && albBrowseId.isEmpty()) {
                        albBrowseId = bid
                        albTitle = txt
                      } else if (bid.startsWith("UC")) {
                        artistNames.add(txt)
                      }
                    }

                    if (albBrowseId.isEmpty()) continue
                    val matchesTarget = artistNames.any { isMatchingArtistName(artistNorm, it) } ||
                        normalizeArtistCollabText(songTitle).contains(artistNorm)
                    val hasOtherArtist = artistNames.any { !isMatchingArtistName(artistNorm, it) } || hasFeatMarker(songTitle)
                    if (!matchesTarget || !hasOtherArtist) continue

                    val thumbs = tr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                    val coverUrl = pickBestInnerTubeThumbUrl(thumbs)
                    if (coverUrl.isEmpty()) continue

                    val combinedArtists = if (artistNames.isNotEmpty()) artistNames.joinToString(", ") else matchedArtistName
                    addCollabAlbum(JSONObject().apply {
                      put("browseId", albBrowseId)
                      put("title", albTitle.ifEmpty { songTitle })
                      put("artist", combinedArtists)
                      put("albumType", "Feat")
                      put("year", "")
                      put("subtitle", "$combinedArtists • Participação")
                      put("coverUrl", coverUrl)
                      put("isCollab", true)
                    })
                  }
                }
              }
            }
          } catch (e: Exception) {
            Log.w("SoundWaveCollabs", "Error searching artist collabs: ${e.message}")
          }
        }

        val jsonOut = outArr.toString()
        if (queryNorm.length >= 2) {
          if (ytArtistCollabsCache.size > 80) ytArtistCollabsCache.clear()
          ytArtistCollabsCache[queryNorm] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeArtistCollabsLoaded) { window.onYouTubeArtistCollabsLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun searchYouTubeMusicSongsAsync(query: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val cacheKey = cleanQuery.lowercase()
        val now = System.currentTimeMillis()
        val cached = if (cacheKey.length >= 2) ytMusicSongSearchCache[cacheKey] else null
        if (cached != null && (now - cached.first) < 15 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeMusicSongsLoaded) { window.onYouTubeMusicSongsLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val outArr = org.json.JSONArray()
        val seenIds = mutableSetOf<String>()

        fun parseSongRenderersFromRoot(root: JSONObject?) {
          if (root == null) return
          val items = mutableListOf<JSONObject>()
          findMusicObjectsByKey(root, "musicResponsiveListItemRenderer", items)
          for (tr in items) {
            if (outArr.length() >= 22) break
            val playWatch = tr.optJSONObject("overlay")
                ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("musicPlayButtonRenderer")
                ?.optJSONObject("playNavigationEndpoint")
                ?.optJSONObject("watchEndpoint")
            val flexCols = tr.optJSONArray("flexColumns")
            val col0TextObj = flexCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
            val col0NavWatch = col0TextObj?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")

            val videoId = tr.optJSONObject("playlistItemData")?.optString("videoId")?.takeIf { it.isNotEmpty() }
                ?: playWatch?.optString("videoId")?.takeIf { it.isNotEmpty() }
                ?: col0NavWatch?.optString("videoId")?.takeIf { it.isNotEmpty() }
                ?: ""
            if (videoId.length != 11 || seenIds.contains(videoId)) continue

            val videoType = playWatch
                ?.optJSONObject("watchEndpointMusicSupportedConfigs")
                ?.optJSONObject("watchEndpointMusicConfig")
                ?.optString("musicVideoType")
                ?.takeIf { it.isNotEmpty() }
                ?: col0NavWatch
                    ?.optJSONObject("watchEndpointMusicSupportedConfigs")
                    ?.optJSONObject("watchEndpointMusicConfig")
                    ?.optString("musicVideoType")
                ?: ""

            val title = extractInnerTubeRunsText(col0TextObj)
            if (title.isEmpty()) continue

            val col1Obj = flexCols?.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
            val col1Runs = col1Obj?.optJSONArray("runs")
            var artist = ""
            var album = ""
            var durSecs = 0
            val fallbackArtists = mutableListOf<String>()
            if (col1Runs != null) {
              for (i in 0 until col1Runs.length()) {
                val r = col1Runs.optJSONObject(i) ?: continue
                val txt = r.optString("text", "").trim()
                if (txt.isEmpty() || txt == "•" || txt == "·" || txt == "-") continue
                val tl = txt.lowercase()
                if (tl == "música" || tl == "musica" || tl == "song" || tl == "vídeo" || tl == "video" || tl == "ep" || tl == "single" || tl == "álbum" || tl == "album") continue
                if (Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$").matches(txt)) {
                  if (durSecs == 0) durSecs = parseHumanDurationToSeconds(txt)
                  continue
                }
                if (tl.contains("tocou") || tl.contains("plays") || tl.contains("visualiza") || tl.contains("views") || tl.contains("ouvintes")) {
                  continue
                }
                val browseId = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId") ?: ""
                if (browseId.startsWith("MPREb_")) {
                  if (album.isEmpty()) album = txt
                  continue
                }
                if (browseId.startsWith("UC")) {
                  artist = if (artist.isEmpty()) txt else "$artist, $txt"
                  continue
                }
                fallbackArtists.add(txt)
              }
            }
            if (artist.isEmpty() && fallbackArtists.isNotEmpty()) {
              artist = fallbackArtists.first()
              if (album.isEmpty() && fallbackArtists.size >= 2) {
                album = fallbackArtists[1]
              }
            }
            if (durSecs == 0) {
              val fixedCols = tr.optJSONArray("fixedColumns")
              val durText = extractInnerTubeRunsText(fixedCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")?.optJSONObject("text"))
              durSecs = parseHumanDurationToSeconds(durText)
            }

            val thumbs = tr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            val thumbUrl = pickBestInnerTubeThumbUrl(thumbs).ifEmpty { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }
            val isAtv = videoType == "MUSIC_VIDEO_TYPE_ATV" || (!videoType.contains("OMV") && !videoType.contains("UGC") && videoType.isNotEmpty())

            seenIds.add(videoId)
            outArr.put(JSONObject().apply {
              put("videoId", videoId)
              put("title", title)
              put("channelTitle", artist.ifEmpty { "Artista" })
              put("artist", artist.ifEmpty { "Artista" })
              put("album", album)
              put("thumbnailUrl", thumbUrl)
              put("duration", durSecs)
              put("musicVideoType", videoType)
              put("isAudioTrack", isAtv || videoType.isEmpty())
              put("source", "SoundWave")
            })
          }
        }

        if (cleanQuery.length >= 2) {
          try {
            // Filtro "Músicas" no YouTube Music (retorna MUSIC_VIDEO_TYPE_ATV — áudio de estúdio limpo sem introdução de clipe)
            val root = postYouTubeMusicInnerTube(
                "search",
                JSONObject().apply {
                  put("query", cleanQuery)
                  put("params", "EgWKAQIIAWoKEAMQBBAJEAoQBQ%3D%3D")
                })
            parseSongRenderersFromRoot(root)

            // Fallback dentro do YouTube Music se o filtro estrito vier vazio
            if (outArr.length() == 0) {
              val fallbackRoot = postYouTubeMusicInnerTube(
                  "search",
                  JSONObject().apply {
                    put("query", cleanQuery)
                  })
              parseSongRenderersFromRoot(fallbackRoot)
            }
          } catch (e: Exception) {
            Log.w("SoundWaveYTMusic", "Error searching YouTube Music songs: ${e.message}")
          }
        }

        val jsonOut = outArr.toString()
        if (outArr.length() > 0 && cacheKey.length >= 2) {
          if (ytMusicSongSearchCache.size > 120) ytMusicSongSearchCache.clear()
          ytMusicSongSearchCache[cacheKey] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeMusicSongsLoaded) { window.onYouTubeMusicSongsLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun fetchYouTubeAlbumDetailAsync(browseId: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val cleanBrowseId = browseId.trim()
        val now = System.currentTimeMillis()
        val cached = if (cleanBrowseId.isNotEmpty()) ytAlbumDetailCache[cleanBrowseId] else null
        if (cached != null && (now - cached.first) < 30 * 60_000L) {
          withContext(Dispatchers.Main) {
            val quotedBody = JSONObject.quote(cached.second)
            val quotedCb = JSONObject.quote(callbackId)
            webView?.evaluateJavascript(
                "if (window.onYouTubeAlbumDetailLoaded) { window.onYouTubeAlbumDetailLoaded($quotedCb, $quotedBody); }",
                null)
          }
          return@launch
        }

        val resultObj = JSONObject()
        try {
          if (cleanBrowseId.isNotEmpty()) {
            val root = postYouTubeMusicInnerTube("browse", JSONObject().apply { put("browseId", cleanBrowseId) })
            if (root != null) {
              var albumTitle = ""
              var albumArtist = ""
              var albumSubtitle = ""
              var albumSecondSubtitle = ""
              var albumCover = ""
              var albumYear = ""
              var playlistId = ""

              val respHeaders = mutableListOf<JSONObject>()
              findMusicObjectsByKey(root, "musicResponsiveHeaderRenderer", respHeaders)
              val hdr = respHeaders.firstOrNull()
              if (hdr != null) {
                albumTitle = extractInnerTubeRunsText(hdr.optJSONObject("title"))
                albumArtist = extractInnerTubeRunsText(hdr.optJSONObject("straplineTextOne"))
                albumSubtitle = extractInnerTubeRunsText(hdr.optJSONObject("subtitle"))
                albumSecondSubtitle = extractInnerTubeRunsText(hdr.optJSONObject("secondSubtitle"))
                val thumbs = hdr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                albumCover = pickBestInnerTubeThumbUrl(thumbs)
              } else {
                val detHeaders = mutableListOf<JSONObject>()
                findMusicObjectsByKey(root, "musicDetailHeaderRenderer", detHeaders)
                val dh = detHeaders.firstOrNull()
                if (dh != null) {
                  albumTitle = extractInnerTubeRunsText(dh.optJSONObject("title"))
                  albumSubtitle = extractInnerTubeRunsText(dh.optJSONObject("subtitle"))
                  albumSecondSubtitle = extractInnerTubeRunsText(dh.optJSONObject("secondSubtitle"))
                  val subParts = albumSubtitle.split("•").map { it.trim() }.filter { it.isNotEmpty() }
                  albumArtist = subParts.firstOrNull { p ->
                    val pl = p.lowercase()
                    pl != "álbum" && pl != "album" && pl != "ep" && pl != "single" && !Regex("^\\d{4}$").matches(p)
                  } ?: ""
                  val thumbs = dh.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                  albumCover = pickBestInnerTubeThumbUrl(thumbs)
                }
              }

              val yearMatch = Regex("\\b(19\\d{2}|20\\d{2})\\b").find(albumSubtitle)
              if (yearMatch != null) {
                albumYear = yearMatch.groupValues[1]
              }

              val trackItems = mutableListOf<JSONObject>()
              findMusicObjectsByKey(root, "musicResponsiveListItemRenderer", trackItems)
              val tracksArray = org.json.JSONArray()
              val seenVids = mutableSetOf<String>()

              for (tr in trackItems) {
                val playWatch = tr.optJSONObject("overlay")
                    ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicPlayButtonRenderer")
                    ?.optJSONObject("playNavigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                val flexCols = tr.optJSONArray("flexColumns")
                val col0TextObj = flexCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
                val col0NavWatch = col0TextObj?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")

                val videoId = tr.optJSONObject("playlistItemData")?.optString("videoId")?.takeIf { it.isNotEmpty() }
                    ?: playWatch?.optString("videoId")?.takeIf { it.isNotEmpty() }
                    ?: col0NavWatch?.optString("videoId")?.takeIf { it.isNotEmpty() }
                    ?: ""
                if (videoId.isEmpty() || seenVids.contains(videoId)) continue
                seenVids.add(videoId)

                if (playlistId.isEmpty()) {
                  playlistId = playWatch?.optString("playlistId")?.takeIf { it.isNotEmpty() }
                      ?: col0NavWatch?.optString("playlistId")?.takeIf { it.isNotEmpty() }
                      ?: ""
                }

                val trackTitle = extractInnerTubeRunsText(col0TextObj).ifEmpty { "Faixa" }
                val col1Text = extractInnerTubeRunsText(flexCols?.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
                val col2Text = extractInnerTubeRunsText(flexCols?.optJSONObject(2)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))

                val isPlaysLabel: (String) -> Boolean = { s ->
                  val sl = s.lowercase()
                  sl.contains("tocou") || sl.contains("plays") || sl.contains("vezes") || sl.contains("views")
                }

                val trackArtist = when {
                  col1Text.isNotEmpty() && !isPlaysLabel(col1Text) -> col1Text
                  albumArtist.isNotEmpty() -> albumArtist
                  else -> "Artista"
                }
                val playsText = when {
                  isPlaysLabel(col2Text) -> col2Text
                  isPlaysLabel(col1Text) -> col1Text
                  else -> ""
                }

                val idxText = extractInnerTubeRunsText(tr.optJSONObject("index"))
                val trackNum = idxText.toIntOrNull() ?: (tracksArray.length() + 1)

                val fixedCols = tr.optJSONArray("fixedColumns")
                val durText = extractInnerTubeRunsText(fixedCols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")?.optJSONObject("text"))
                val durSecs = parseHumanDurationToSeconds(durText)
                val itemThumbs = tr.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                val itemCover = if (cleanBrowseId.startsWith("VL")) pickBestInnerTubeThumbUrl(itemThumbs) else ""
                val fallbackThumb = itemCover.ifEmpty { albumCover.ifEmpty { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" } }

                tracksArray.put(JSONObject().apply {
                  put("trackNumber", trackNum)
                  put("videoId", videoId)
                  put("title", trackTitle)
                  put("artist", trackArtist)
                  put("channelTitle", trackArtist)
                  put("album", albumTitle)
                  put("coverUrl", fallbackThumb)
                  put("durationText", durText)
                  put("duration", durSecs)
                  put("playsText", playsText)
                })
              }

              resultObj.put("browseId", cleanBrowseId)
              resultObj.put("playlistId", playlistId)
              resultObj.put("title", albumTitle.ifEmpty { "Álbum" })
              resultObj.put("artist", albumArtist.ifEmpty { "Artista" })
              resultObj.put("subtitle", albumSubtitle)
              resultObj.put("secondSubtitle", albumSecondSubtitle)
              resultObj.put("year", albumYear)
              resultObj.put("coverUrl", albumCover)
              resultObj.put("tracks", tracksArray)
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWaveAlbums", "Error fetching album detail: ${e.message}")
        }

        val jsonOut = resultObj.toString()
        if (resultObj.optJSONArray("tracks")?.length() ?: 0 > 0) {
          if (ytAlbumDetailCache.size > 60) ytAlbumDetailCache.clear()
          ytAlbumDetailCache[cleanBrowseId] = System.currentTimeMillis() to jsonOut
        }
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeAlbumDetailLoaded) { window.onYouTubeAlbumDetailLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun fetchYouTubeDiscoverAsync(categoryQuery: String, publishedAfterIso: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val resultsArray = org.json.JSONArray()
        val seenVideoIds = mutableSetOf<String>()
        val cleanQuery = categoryQuery.trim().ifEmpty { "musica lancamento brasil" }
        val officialQuery = if (!cleanQuery.contains("oficial", ignoreCase = true) && !cleanQuery.contains("vevo", ignoreCase = true)) {
          "\"Vídeo Oficial\" $cleanQuery"
        } else {
          cleanQuery
        }
        val encodedQuery = try { URLEncoder.encode(officialQuery, "UTF-8") } catch (_: Exception) { "" }
        val encodedPub = try { URLEncoder.encode(publishedAfterIso.trim(), "UTF-8") } catch (_: Exception) { "" }
        val apiKey = try { BuildConfig.YOUTUBE_API_KEY.trim() } catch (_: Exception) { "" }

        val isInternationalQuery =
            cleanQuery.contains("Official Music Video", ignoreCase = true) &&
                cleanQuery.contains("-clipe", ignoreCase = true)
        val regionParam = if (isInternationalQuery) "regionCode=US&relevanceLanguage=en" else "regionCode=BR&relevanceLanguage=pt"
        val acceptLangHeader = if (isInternationalQuery) "en-US,en;q=0.9" else "pt-BR,pt;q=0.9,en-US;q=0.8"

        if (encodedQuery.isNotEmpty() &&
            apiKey.isNotEmpty() &&
            apiKey != "MY_YOUTUBE_API_KEY" &&
            !apiKey.startsWith("YOUR_")) {
          try {
            val pubParam = if (encodedPub.isNotEmpty()) "&publishedAfter=$encodedPub" else ""
            val searchUrl =
                "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&videoCategoryId=10&videoEmbeddable=true&$regionParam&order=relevance&maxResults=25&q=$encodedQuery$pubParam&key=$apiKey"
            val req =
                Request.Builder()
                    .url(searchUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                    .header("Accept", "application/json")
                    .build()

            val tempItems = mutableListOf<JSONObject>()
            val idList = mutableListOf<String>()

            okHttpClient.newCall(req).execute().use { resp ->
              if (resp.isSuccessful) {
                val bodyStr = resp.body?.string() ?: ""
                val json = JSONObject(bodyStr)
                val items = json.optJSONArray("items")
                if (items != null) {
                  for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val idObj = item.optJSONObject("id")
                    val videoId = idObj?.optString("videoId") ?: ""
                    val snippet = item.optJSONObject("snippet") ?: continue
                    if (videoId.isNotEmpty() && !seenVideoIds.contains(videoId)) {
                      val title =
                          android.text.Html.fromHtml(
                                  snippet.optString("title", "Vídeo Musical"),
                                  android.text.Html.FROM_HTML_MODE_LEGACY)
                              .toString()
                      val channelTitle = snippet.optString("channelTitle", "YouTube")
                      
                      // Filtrar estritamente canais oficiais / gravadoras / lançamentos legítimos
                      val isOfficial = isOfficialMusicChannelOrRelease(channelTitle, title, false)
                      if (!isOfficial) continue

                      seenVideoIds.add(videoId)
                      idList.add(videoId)
                      val publishedAt = snippet.optString("publishedAt", "")
                      val isNew24h = try {
                        if (publishedAt.isNotEmpty()) {
                          val pubMillis = java.time.Instant.parse(publishedAt).toEpochMilli()
                          val diff = System.currentTimeMillis() - pubMillis
                          diff in -3_600_000L..(24 * 3_600_000L)
                        } else false
                      } catch (_: Exception) {
                        false
                      }
                      val thumbs = snippet.optJSONObject("thumbnails")
                      val thumbUrl =
                          thumbs?.optJSONObject("high")?.optString("url")
                              ?: thumbs?.optJSONObject("medium")?.optString("url")
                              ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                      tempItems.add(
                          JSONObject().apply {
                            put("videoId", videoId)
                            put("title", title)
                            put("channelTitle", channelTitle)
                            put("thumbnailUrl", thumbUrl)
                            put("publishedAt", publishedAt)
                            put("isNew24h", isNew24h)
                            put("duration", 0)
                            put("isOfficial", true)
                            put("source", "YouTube Oficial")
                          })
                    }
                  }
                }
              }
            }

            if (idList.isNotEmpty()) {
              val durationMap = mutableMapOf<String, Int>()
              try {
                val idsCsv = URLEncoder.encode(idList.joinToString(","), "UTF-8")
                val detailsUrl =
                    "https://www.googleapis.com/youtube/v3/videos?part=contentDetails&id=$idsCsv&key=$apiKey"
                val detailsReq =
                    Request.Builder()
                        .url(detailsUrl)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                        .build()
                okHttpClient.newCall(detailsReq).execute().use { dResp ->
                  if (dResp.isSuccessful) {
                    val dJson = JSONObject(dResp.body?.string() ?: "{}")
                    val dItems = dJson.optJSONArray("items")
                    if (dItems != null) {
                      for (j in 0 until dItems.length()) {
                        val dObj = dItems.optJSONObject(j) ?: continue
                        val vId = dObj.optString("id")
                        val isoDur = dObj.optJSONObject("contentDetails")?.optString("duration")
                        val secs = parseIso8601DurationToSeconds(isoDur)
                        if (vId.isNotEmpty() && secs > 0) {
                          durationMap[vId] = secs
                        }
                      }
                    }
                  }
                }
              } catch (e: Exception) {
                Log.w("SoundWaveDiscover", "Error fetching video durations: ${e.message}")
              }

              for (obj in tempItems) {
                val vId = obj.optString("videoId")
                if (durationMap.containsKey(vId)) {
                  obj.put("duration", durationMap[vId] ?: 0)
                }
                resultsArray.put(obj)
              }
            }
          } catch (e: Exception) {
            Log.w("SoundWaveDiscover", "YouTube Data API v3 discover error: ${e.message}")
          }
        }

        // Fallback recente: busca primeiro lançamentos das últimas 24h (sp=EgIIAg%253D%253D) + esta semana (sp=CAISAhAB)
        if (resultsArray.length() == 0 && encodedQuery.isNotEmpty()) {
          val spFilters = listOf("EgIIAg%253D%253D", "CAISAhAB")
          for (spFilter in spFilters) {
            if (resultsArray.length() >= 20) break
            try {
              val ytSearchUrl = "https://www.youtube.com/results?search_query=$encodedQuery&sp=$spFilter"
              val req =
                  Request.Builder()
                      .url(ytSearchUrl)
                      .header(
                          "User-Agent",
                          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
                      .header("Accept-Language", acceptLangHeader)
                      .build()
              okHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                  val html = resp.body?.string() ?: ""
                  val marker = "var ytInitialData = "
                  val startIdx = html.indexOf(marker)
                  if (startIdx != -1) {
                    val jsonStart = startIdx + marker.length
                    val endIdx = html.indexOf(";</script>", jsonStart)
                    if (endIdx != -1) {
                      val rawJson = html.substring(jsonStart, endIdx).trim()
                      val rootObj = JSONObject(rawJson)
                      val extracted = mutableListOf<JSONObject>()
                      extractVideoRenderersFromJson(rootObj, extracted, seenVideoIds, onlyOfficial = true)
                      for (item in extracted) {
                        if (spFilter == "EgIIAg%253D%253D") {
                          item.put("isNew24h", true)
                        }
                        resultsArray.put(item)
                      }
                    }
                  }
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveDiscover", "YouTube discover fallback error ($spFilter): ${e.message}")
            }
          }
        }

        val jsonOut = resultsArray.toString()
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onYouTubeDiscoverLoaded) { window.onYouTubeDiscoverLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun fetchOfficialChartsAndReleasesAsync(genreKey: String, callbackId: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        val resultsArray = org.json.JSONArray()
        val seenKeys = mutableSetOf<String>()

        try {
          val rssUrl = "https://rss.applemarketingtools.com/api/v2/br/music/most-played/50/songs.json"
          val req = Request.Builder()
              .url(rssUrl)
              .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
              .build()

          okHttpClient.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
              val body = resp.body?.string() ?: ""
              val json = JSONObject(body)
              val feed = json.optJSONObject("feed")
              val results = feed?.optJSONArray("results")
              if (results != null) {
                for (i in 0 until results.length()) {
                  val item = results.optJSONObject(i) ?: continue
                  val id = item.optString("id")
                  val name = item.optString("name")
                  val artist = item.optString("artistName")
                  val releaseDate = item.optString("releaseDate")
                  val rawArt = item.optString("artworkUrl100")
                  val coverArt = if (rawArt.isNotEmpty()) rawArt.replace("100x100bb", "600x600bb") else ""
                  val genresArr = item.optJSONArray("genres")
                  val genreName = genresArr?.optJSONObject(0)?.optString("name") ?: "Música"

                  val dedup = "${artist.lowercase()}_${name.lowercase()}"
                  if (name.isNotEmpty() && !seenKeys.contains(dedup)) {
                    seenKeys.add(dedup)
                    resultsArray.put(JSONObject().apply {
                      put("id", "it_$id")
                      put("title", name)
                      put("artist", artist)
                      put("album", "Lançamentos & Top Brasil")
                      put("releaseDate", releaseDate)
                      put("coverUrl", coverArt)
                      put("genre", genreName)
                      put("source", "Apple Music Brasil")
                      put("rank", i + 1)
                    })
                  }
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWaveDiscover", "Error fetching Apple RSS: ${e.message}")
        }

        if (resultsArray.length() < 12) {
          try {
            val q = if (genreKey.isNotEmpty() && genreKey != "brasil" && genreKey != "all") {
              "lancamentos $genreKey"
            } else {
              "lancamentos brasil 2026"
            }
            val enc = URLEncoder.encode(q, "UTF-8")
            val itunesUrl = "https://itunes.apple.com/search?term=$enc&entity=song&limit=30&country=BR"
            val req = Request.Builder().url(itunesUrl).build()
            okHttpClient.newCall(req).execute().use { resp ->
              if (resp.isSuccessful) {
                val json = JSONObject(resp.body?.string() ?: "{}")
                val res = json.optJSONArray("results")
                if (res != null) {
                  for (i in 0 until res.length()) {
                    val item = res.optJSONObject(i) ?: continue
                    val tName = item.optString("trackName")
                    val aName = item.optString("artistName")
                    val cName = item.optString("collectionName")
                    val rawDate = item.optString("releaseDate")
                    val prevUrl = item.optString("previewUrl")
                    val art = item.optString("artworkUrl100").replace("100x100bb", "600x600bb")
                    val durSecs = (item.optLong("trackTimeMillis", 0) / 1000).toInt()

                    val dedup = "${aName.lowercase()}_${tName.lowercase()}"
                    if (tName.isNotEmpty() && !seenKeys.contains(dedup)) {
                      seenKeys.add(dedup)
                      resultsArray.put(JSONObject().apply {
                        put("id", "it_${item.optString("trackId")}")
                        put("title", tName)
                        put("artist", aName)
                        put("album", cName)
                        put("releaseDate", if (rawDate.length >= 10) rawDate.substring(0, 10) else rawDate)
                        put("coverUrl", art)
                        put("previewUrl", prevUrl)
                        put("duration", durSecs)
                        put("genre", item.optString("primaryGenreName", "Geral"))
                        put("source", "Apple iTunes")
                      })
                    }
                  }
                }
              }
            }
          } catch (e: Exception) {
            Log.w("SoundWaveDiscover", "Error fetching iTunes: ${e.message}")
          }
        }

        val jsonOut = resultsArray.toString()
        withContext(Dispatchers.Main) {
          val quotedBody = JSONObject.quote(jsonOut)
          val quotedCb = JSONObject.quote(callbackId)
          webView?.evaluateJavascript(
              "if (window.onOfficialDiscoverLoaded) { window.onOfficialDiscoverLoaded($quotedCb, $quotedBody); }",
              null)
        }
      }
    }

    @JavascriptInterface
    fun copyLocalFileToPublicDownloads(sourcePath: String, suggestedName: String): String {
      return try {
        val cleanPath = if (sourcePath.startsWith("file://")) Uri.parse(sourcePath).path ?: sourcePath.removePrefix("file://") else sourcePath
        val srcFile = File(cleanPath)
        if (!srcFile.exists() || srcFile.length() < 1024L) return ""
        val cleanBase = suggestedName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { srcFile.name }
        val ext = if (cleanBase.contains(".")) "" else "." + srcFile.extension.ifEmpty { "mp3" }
        val finalFileName = "$cleanBase$ext"
        val soundWaveSubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SoundWave")
        if (!soundWaveSubDir.exists()) soundWaveSubDir.mkdirs()
        val destFile = File(soundWaveSubDir, finalFileName)
        srcFile.copyTo(destFile, overwrite = true)

        android.media.MediaScannerConnection.scanFile(
            applicationContext,
            arrayOf(destFile.absolutePath),
            arrayOf(if (finalFileName.endsWith(".flac", true)) "audio/flac" else "audio/mpeg"),
            null
        )
        runOnUiThread {
          Toast.makeText(this@MainActivity, "📁 Salvo com sucesso em Download/SoundWave: $finalFileName", Toast.LENGTH_LONG).show()
        }
        val quotedName = JSONObject.quote(finalFileName)
        val quotedPath = JSONObject.quote(destFile.absolutePath)
        webView?.post {
          webView?.evaluateJavascript(
              "if (window.onNativeDownloadRegistered) { window.onNativeDownloadRegistered($quotedName, $quotedPath); }",
              null)
        }
        destFile.absolutePath
      } catch (e: Exception) {
        Log.w("SoundWave", "copyLocalFileToPublicDownloads error: ${e.message}")
        ""
      }
    }

    @JavascriptInterface
    fun downloadAudioFileNative(url: String, suggestedName: String): Boolean {
      if (url.startsWith("file://") || url.startsWith("/")) {
        val path = copyLocalFileToPublicDownloads(url, suggestedName)
        return path.isNotEmpty()
      }
      if (!url.startsWith("http://") && !url.startsWith("https://")) return false
      runOnUiThread {
        try {
          val cleanBase =
              suggestedName
                  .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                  .replace(Regex("\\s+"), " ")
                  .trim()
                  .ifEmpty { "SoundWave_Track" }
          val ext =
              when {
                cleanBase.endsWith(".mp3", true) ||
                    cleanBase.endsWith(".m4a", true) ||
                    cleanBase.endsWith(".flac", true) ||
                    cleanBase.endsWith(".ogg", true) ||
                    cleanBase.endsWith(".wav", true) -> ""
                url.contains(".flac", true) -> ".flac"
                url.contains(".m4a", true) -> ".m4a"
                url.contains(".ogg", true) -> ".ogg"
                else -> ".mp3"
              }
          val finalFileName = "$cleanBase$ext"
          val mimeType =
              when {
                finalFileName.endsWith(".flac", true) -> "audio/flac"
                finalFileName.endsWith(".m4a", true) -> "audio/mp4"
                finalFileName.endsWith(".ogg", true) -> "audio/ogg"
                else -> "audio/mpeg"
              }

          val soundWaveSubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SoundWave")
          if (!soundWaveSubDir.exists()) {
            soundWaveSubDir.mkdirs()
          }

          val request =
              DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimeType)
                addRequestHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                val slskHost = try { Uri.parse(url).host?.lowercase() ?: "" } catch (_: Exception) { "" }
                if (url.startsWith("http://192.168.0.108:5030") || slskHost.contains("emdstecnologia.com.br")) {
                  addRequestHeader("X-API-Key", "minha_chave_secreta_2026")
                }
                setDescription("Baixando música via SoundWave")
                setTitle(finalFileName)
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "SoundWave/$finalFileName")
              }
          val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
          val downloadId = manager.enqueue(request)
          Toast.makeText(this@MainActivity, "⬇️ Download iniciado em Download/SoundWave: $finalFileName", Toast.LENGTH_SHORT).show()

          val quotedName = JSONObject.quote(finalFileName)
          val quotedUrl = JSONObject.quote(url)
          webView?.evaluateJavascript(
              "if (window.onNativeDownloadRegistered) { window.onNativeDownloadRegistered($quotedName, $quotedUrl); }",
              null)

          monitorDownloadProgress(downloadId, finalFileName, manager)
        } catch (e: Exception) {
          Log.w("SoundWaveDownload", "Error downloading audio: ${e.message}")
          Toast.makeText(this@MainActivity, "Erro ao iniciar download: ${e.message}", Toast.LENGTH_SHORT).show()
        }
      }
      return true
    }

    @Volatile private var mediaPlayer: android.media.MediaPlayer? = null
    private val eqLock = Any()
    private var audioEqualizer: android.media.audiofx.Equalizer? = null
    private var audioBassBoost: android.media.audiofx.BassBoost? = null
    @Volatile private var audioEqualizerSessionId: Int = -1
    @Volatile private var eqPrefsLoaded: Boolean = false
    @Volatile private var isEqEnabledPref: Boolean = true
    @Volatile private var savedEqPreset: Int = 0
    @Volatile private var savedBassStrength: Int = 0
    private val savedBandLevels = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    private fun ensureEqualizerPrefsLoaded() {
      if (eqPrefsLoaded) return
      synchronized(eqLock) {
        if (eqPrefsLoaded) return
        try {
          val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
          isEqEnabledPref = prefs.getBoolean("equalizer_enabled", true)
          savedEqPreset = prefs.getInt("equalizer_preset_id", 0)
          savedBassStrength = prefs.getInt("equalizer_bass_strength", 0)
          val bandsJson = prefs.getString("equalizer_band_levels", null)
          if (!bandsJson.isNullOrEmpty()) {
            val obj = org.json.JSONObject(bandsJson)
            val keys = obj.keys()
            while (keys.hasNext()) {
              val k = keys.next()
              val idx = k.toIntOrNull()
              if (idx != null) {
                savedBandLevels[idx] = obj.optInt(k, 0)
              }
            }
          }
        } catch (_: Exception) {}
        eqPrefsLoaded = true
      }
    }

    private fun persistEqualizerPrefs() {
      try {
        val obj = org.json.JSONObject()
        savedBandLevels.forEach { (band, lvl) ->
          obj.put(band.toString(), lvl)
        }
        getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("equalizer_enabled", isEqEnabledPref)
            .putInt("equalizer_preset_id", savedEqPreset)
            .putInt("equalizer_bass_strength", savedBassStrength)
            .putString("equalizer_band_levels", obj.toString())
            .apply()
      } catch (_: Exception) {}
    }

    private fun resolveBassStrengthForPreset(presetName: String, presetIndex: Int): Int {
      val n = presetName.lowercase()
      return when {
        n.contains("bass") -> 700
        n.contains("hip") -> 560
        n.contains("dance") || n.contains("eletr") || n.contains("electro") -> 520
        n.contains("heavy") || n.contains("metal") -> 420
        n.contains("rock") -> 360
        n.contains("pop") -> 240
        n.contains("jazz") -> 180
        n.contains("class") || n.contains("clássic") -> 150
        n.contains("folk") -> 100
        n.contains("vocal") || n.contains("normal") || n.contains("flat") -> 0
        else -> when (presetIndex) {
          1 -> 240
          2 -> 360
          3 -> 180
          4 -> 150
          5 -> 700
          6 -> 0
          7 -> 520
          else -> 0
        }
      }
    }

    private fun resolveCurveForPreset(
        presetName: String,
        presetIndex: Int,
        numBands: Int,
        minL: Int,
        maxL: Int
    ): List<Int> {
      val n = presetName.lowercase()
      // 5-band musical curves in millibels (scaled proportionally to device range)
      val base5 = when {
        n.contains("normal") || n.contains("flat") -> listOf(0, 0, 0, 0, 0)
        n.contains("bass") -> listOf(1050, 700, 150, -100, -150)
        n.contains("hip") -> listOf(900, 550, -100, 250, 550)
        n.contains("dance") || n.contains("eletr") || n.contains("electro") -> listOf(850, 400, -150, 450, 800)
        n.contains("heavy") || n.contains("metal") -> listOf(750, 250, -250, 500, 850)
        n.contains("rock") -> listOf(750, 350, -200, 400, 750)
        n.contains("pop") -> listOf(-150, 350, 700, 350, -150)
        n.contains("jazz") -> listOf(350, 200, -250, 350, 650)
        n.contains("class") || n.contains("clássic") -> listOf(600, 350, -200, 550, 500)
        n.contains("folk") -> listOf(350, 100, 0, 300, -150)
        n.contains("vocal") -> listOf(-450, -150, 800, 600, -200)
        else -> when (presetIndex) {
          0 -> listOf(0, 0, 0, 0, 0)
          1 -> listOf(-150, 350, 700, 350, -150)
          2 -> listOf(750, 350, -200, 400, 750)
          3 -> listOf(350, 200, -250, 350, 650)
          4 -> listOf(600, 350, -200, 550, 500)
          5 -> listOf(1050, 700, 150, -100, -150)
          6 -> listOf(-450, -150, 800, 600, -200)
          7 -> listOf(850, 400, -150, 450, 800)
          else -> listOf(0, 0, 0, 0, 0)
        }
      }
      val scale = kotlin.math.min(kotlin.math.abs(minL), kotlin.math.abs(maxL)) / 1500.0
      if (numBands <= 0) return emptyList()
      return List(numBands) { idx ->
        val pos = if (numBands == 1) 0.0 else idx.toDouble() / (numBands - 1) * (base5.size - 1)
        val lo = pos.toInt().coerceIn(0, base5.size - 1)
        val hi = (lo + 1).coerceIn(0, base5.size - 1)
        val frac = pos - lo
        val interp = base5[lo] + (base5[hi] - base5[lo]) * frac
        (interp * scale).toInt().coerceIn(minL, maxL)
      }
    }

    private fun applyBassBoostState(strength: Int, enabled: Boolean) {
      try {
        val bb = audioBassBoost ?: return
        if (!bb.strengthSupported && strength > 0) {
          bb.enabled = enabled
          return
        }
        bb.setStrength(strength.coerceIn(0, 1000).toShort())
        bb.enabled = enabled && strength > 0
      } catch (_: Exception) {}
    }

    private fun applySavedEqualizerSettings(eq: android.media.audiofx.Equalizer) {
      try {
        ensureEqualizerPrefsLoaded()
        eq.enabled = isEqEnabledPref
        val numBands = eq.numberOfBands.toInt()
        val range = try { eq.bandLevelRange } catch (_: Exception) { null }
        val minL = if (range != null && range.isNotEmpty()) range[0].toInt() else -1500
        val maxL = if (range != null && range.size > 1) range[1].toInt() else 1500

        if (savedBandLevels.isNotEmpty()) {
          savedBandLevels.forEach { (band, lvl) ->
            if (band in 0 until numBands) {
              try {
                eq.setBandLevel(band.toShort(), lvl.coerceIn(minL, maxL).toShort())
              } catch (_: Exception) {}
            }
          }
        } else if (savedEqPreset >= 0 && savedEqPreset < eq.numberOfPresets) {
          try { eq.usePreset(savedEqPreset.toShort()) } catch (_: Exception) {}
        }
        applyBassBoostState(savedBassStrength, isEqEnabledPref)
      } catch (e: Exception) {
        Log.w("SoundWave", "Error applying saved equalizer: ${e.message}")
      }
    }

    private fun ensureEqualizer(): android.media.audiofx.Equalizer? {
      synchronized(eqLock) {
        val targetSessionId = try {
          val mp = mediaPlayer
          if (mp != null && isNativePrepared) mp.audioSessionId else 0
        } catch (_: Exception) { 0 }

        if (audioEqualizer != null && (audioEqualizerSessionId == targetSessionId || targetSessionId == 0 && audioEqualizerSessionId > 0)) {
          // Keep existing equalizer unless we just got a real MediaPlayer session to upgrade from session 0
          return audioEqualizer
        }

        return initEqualizerInternal(targetSessionId)
      }
    }

    private fun initEqualizerInternal(audioSessionId: Int): android.media.audiofx.Equalizer? {
      try {
        releaseEqualizerInternal()
        val eq = try {
          android.media.audiofx.Equalizer(1000, audioSessionId)
        } catch (_: Exception) {
          android.media.audiofx.Equalizer(0, audioSessionId)
        }
        val bb = try {
          android.media.audiofx.BassBoost(1000, audioSessionId)
        } catch (_: Exception) {
          try { android.media.audiofx.BassBoost(0, audioSessionId) } catch (_: Exception) { null }
        }
        audioEqualizer = eq
        audioBassBoost = bb
        audioEqualizerSessionId = audioSessionId
        applySavedEqualizerSettings(eq)
        return eq
      } catch (e: Exception) {
        Log.w("SoundWave", "Error initializing Equalizer (session=$audioSessionId): ${e.message}")
        return null
      }
    }

    private fun initEqualizer(audioSessionId: Int) {
      synchronized(eqLock) {
        initEqualizerInternal(audioSessionId)
      }
    }

    private fun releaseEqualizerInternal() {
      try { audioBassBoost?.release() } catch (_: Exception) {}
      audioBassBoost = null
      try { audioEqualizer?.release() } catch (_: Exception) {}
      audioEqualizer = null
      audioEqualizerSessionId = -1
    }

    private fun releaseEqualizer() {
      synchronized(eqLock) {
        releaseEqualizerInternal()
      }
    }

    private var currentPfd: android.os.ParcelFileDescriptor? = null
    private var progressJob: kotlinx.coroutines.Job? = null
    private var playAudioJob: kotlinx.coroutines.Job? = null
    private var liveRadioPrepareTimeoutJob: kotlinx.coroutines.Job? = null
    @Volatile private var nativeSpeed: Float = 1.0f
    @Volatile private var nativePlayGeneration: Long = 0L
    @Volatile private var nativePauseRequested: Boolean = false
    @Volatile private var isNativePrepared: Boolean = false

    @JavascriptInterface
    fun setPlaybackSpeedNative(speed: Float) {
      nativeSpeed = speed
      runOnUiThread {
        try {
          if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && isNativePrepared) {
            mediaPlayer?.let { mp ->
              val params = mp.playbackParams
              params.speed = speed
              mp.playbackParams = params
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWave", "Error setting playback speed native: ${e.message}")
        }
      }
    }

    private fun stopAndReleaseMediaPlayer() {
      progressJob?.cancel()
      liveRadioPrepareTimeoutJob?.cancel()
      liveRadioPrepareTimeoutJob = null
      isNativePrepared = false
      releaseEqualizer()
      try {
        mediaPlayer?.let { oldPlayer ->
          oldPlayer.setOnPreparedListener(null)
          oldPlayer.setOnCompletionListener(null)
          oldPlayer.setOnErrorListener(null)
          try {
            if (oldPlayer.isPlaying) oldPlayer.stop()
          } catch (_: Exception) {}
          try {
            oldPlayer.reset()
          } catch (_: Exception) {}
          oldPlayer.release()
        }
      } catch (_: Exception) {}
      mediaPlayer = null
      try { currentPfd?.close() } catch (_: Exception) {}
      currentPfd = null
    }

    @JavascriptInterface
    fun playLiveRadioNative(url: String): Boolean {
      Log.d("SoundWaveRadio", "playLiveRadioNative: $url")
      return playAudioNativeInternal(url, isLiveStream = true)
    }

    @JavascriptInterface
    fun playAudioNative(url: String): Boolean {
      return playAudioNativeInternal(url, isLiveStream = false)
    }

    private fun playAudioNativeInternal(url: String, isLiveStream: Boolean): Boolean {
      if (url.startsWith("magnet:")) return false
      val myGen = ++nativePlayGeneration
      nativePauseRequested = false
      mediaServiceStoppedByUser = false
      isNativePrepared = false
      playAudioJob?.cancel()
      liveRadioPrepareTimeoutJob?.cancel()
      liveRadioPrepareTimeoutJob = null
      playAudioJob = lifecycleScope.launch(Dispatchers.IO) {
        withContext(Dispatchers.Main) {
          stopAndReleaseMediaPlayer()
        }

        if (!isActive || myGen != nativePlayGeneration) return@launch

        val uri = Uri.parse(url)
        var pfdToUse: android.os.ParcelFileDescriptor? = null
        var localPath: String? = null
        var resolvedStreamUrl: String = url
        var liveHttpErrorCode: Int = 0
        val liveHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36",
            "Icy-MetaData" to "0",
            "Accept" to "*/*"
        )

        try {
          if (url.startsWith("content://")) {
            try {
              pfdToUse = contentResolver.openFileDescriptor(uri, "r")
            } catch (e: Exception) {
              Log.w("SoundWave", "Failed to open PFD for content URI: ${e.message}")
            }
          } else if (isLiveStream && (url.startsWith("http://") || url.startsWith("https://"))) {
            // Rádio ao vivo: NÃO fazer cache em disco (stream infinito), NÃO enviar Range,
            // mas resolver redirecionamentos 302 e validar status HTTP rapidamente antes do MediaPlayer.
            try {
              val radioClient =
                  okHttpClient.newBuilder()
                      .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                      .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                      .followRedirects(true)
                      .followSslRedirects(true)
                      .build()
              val radioReq =
                  Request.Builder()
                      .url(url)
                      .header("User-Agent", liveHeaders["User-Agent"]!!)
                      .header("Icy-MetaData", "0")
                      .header("Accept", "*/*")
                      .build()
              radioClient.newCall(radioReq).execute().use { resp ->
                resolvedStreamUrl = resp.request.url.toString()
                val code = resp.code
                val ct = resp.header("Content-Type") ?: ""
                Log.d("SoundWaveRadio", "Probe HTTP $code | ct=$ct | final=$resolvedStreamUrl")
                if (code >= 400) {
                  liveHttpErrorCode = code
                }
              }
            } catch (e: Exception) {
              Log.w("SoundWaveRadio", "Live redirect probe failed for $url: ${e.message}")
              resolvedStreamUrl = url
            }

            if (liveHttpErrorCode >= 400) {
              if (isActive && myGen == nativePlayGeneration) {
                Log.e("SoundWaveRadio", "Aborting MediaPlayer for live stream HTTP $liveHttpErrorCode: $url")
                notifyNativeAudioError(-1001, liveHttpErrorCode)
              }
              return@launch
            }
          } else if (url.startsWith("http://") || url.startsWith("https://")) {
            val hash = Math.abs(url.hashCode())
            val ext = if (url.contains(".m4a", true)) ".m4a" else ".mp3"
            val cacheFile = File(cacheDir, "audio_full_$hash$ext")

            if (isAudioCachePrefEnabled() && cacheFile.exists() && cacheFile.length() > 30000) {
              cacheFile.setLastModified(System.currentTimeMillis())
              localPath = cacheFile.absolutePath
            } else if (isAudioCachePrefEnabled()) {
              // Fast check: for short previews (< 2.5MB) cache synchronously; for full tracks stream immediately and resolve redirects
              val isLikelyPreview =
                  url.contains("itunes.apple.com", true) ||
                      url.contains("dzcdn.net", true) ||
                      url.contains("cdns-preview", true)
              if (isLikelyPreview) {
                try {
                  val req =
                      Request.Builder()
                          .url(url)
                          .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                          .build()
                  okHttpClient.newCall(req).execute().use { resp ->
                    resolvedStreamUrl = resp.request.url.toString()
                    val contentLength = resp.body?.contentLength() ?: -1L
                    if (resp.isSuccessful && contentLength in 1..2800000L) {
                      resp.body?.byteStream()?.use { input ->
                        FileOutputStream(cacheFile).use { output -> input.copyTo(output) }
                      }
                      if (cacheFile.exists() && cacheFile.length() > 30000) {
                        cacheFile.setLastModified(System.currentTimeMillis())
                        pruneAudioStreamCache()
                        localPath = cacheFile.absolutePath
                      }
                    }
                  }
                } catch (e: Exception) {
                  Log.w("SoundWave", "Preview cache download failed for $url: ${e.message}")
                  if (cacheFile.exists()) cacheFile.delete()
                }
              } else {
                // For full-length streams (Internet Archive, Audius, Open Audio), resolve redirect URL quickly without downloading entire file first
                try {
                  val headReq =
                      Request.Builder()
                          .url(url)
                          .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                          .header("Range", "bytes=0-1")
                          .build()
                  okHttpClient.newCall(headReq).execute().use { resp ->
                    resolvedStreamUrl = resp.request.url.toString()
                  }
                  if (isAudioCachePrefEnabled()) {
                    cacheStreamAudioInBackground(resolvedStreamUrl, cacheFile)
                  }
                } catch (_: Exception) {
                  resolvedStreamUrl = url
                  if (cacheFile.exists() && cacheFile.length() > 30000) {
                    localPath = cacheFile.absolutePath
                  }
                }
              }
            }
          } else {
            val cleanPath = if (url.startsWith("file://")) Uri.parse(url).path ?: url.removePrefix("file://") else url
            val file = File(cleanPath)
            if (file.exists() && file.canRead() && file.length() > 0) {
              localPath = file.absolutePath
            }
          }
        } catch (e: Exception) {
          Log.w("SoundWave", "Error preparing data source for $url: ${e.message}")
        }

        if (!isActive || myGen != nativePlayGeneration) {
          try { pfdToUse?.close() } catch (_: Exception) {}
          return@launch
        }

        withContext(Dispatchers.Main) {
          if (!isActive || myGen != nativePlayGeneration) {
            try { pfdToUse?.close() } catch (_: Exception) {}
            return@withContext
          }

          try {
            currentPfd = pfdToUse
            val player = android.media.MediaPlayer().apply {
              setAudioAttributes(
                  android.media.AudioAttributes.Builder()
                      .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                      .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                      .build())
            }
            mediaPlayer = player

            try {
              if (pfdToUse != null) {
                player.setDataSource(pfdToUse.fileDescriptor)
              } else if (!localPath.isNullOrEmpty()) {
                player.setDataSource(localPath)
              } else {
                if (resolvedStreamUrl.startsWith("http")) {
                  if (isLiveStream) {
                    player.setDataSource(applicationContext, Uri.parse(resolvedStreamUrl), liveHeaders)
                  } else {
                    player.setDataSource(resolvedStreamUrl)
                  }
                } else {
                  player.setDataSource(applicationContext, uri)
                }
              }
            } catch (dsErr: Exception) {
              Log.e("SoundWave", "MediaPlayer setDataSource failed: ${dsErr.message}")
              throw dsErr
            }

            player.setOnPreparedListener {
              try {
                if (mediaPlayer != player || myGen != nativePlayGeneration) return@setOnPreparedListener
                liveRadioPrepareTimeoutJob?.cancel()
                liveRadioPrepareTimeoutJob = null
                isNativePrepared = true
                val dur = if (isLiveStream) 0.0 else (player.duration / 1000.0).coerceAtLeast(0.0)
                if (nativePauseRequested) {
                  isAudioPlaying = false
                  webView?.post {
                    webView?.evaluateJavascript(
                        "if (window.onNativeAudioPrepared) { window.onNativeAudioPrepared($dur, false); }",
                        null)
                  }
                  return@setOnPreparedListener
                }
                requestAudioFocus()
                try {
                  initEqualizer(player.audioSessionId)
                } catch (_: Exception) {}
                if (!isLiveStream && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && nativeSpeed != 1.0f) {
                  try {
                    val params = player.playbackParams
                    params.speed = nativeSpeed
                    player.playbackParams = params
                  } catch (_: Exception) {}
                }
                player.start()
                isAudioPlaying = true
                webView?.post {
                  webView?.evaluateJavascript(
                      "if (window.onNativeAudioPrepared) { window.onNativeAudioPrepared($dur, true); }",
                      null)
                }
                startNativeProgressUpdater()
              } catch (e: Exception) {
                Log.e("SoundWave", "Error starting prepared player: ${e.message}")
                notifyNativeAudioError(1, -1)
              }
            }

            player.setOnCompletionListener {
              try {
                if (mediaPlayer != player || myGen != nativePlayGeneration) return@setOnCompletionListener
                isAudioPlaying = false
                progressJob?.cancel()
                webView?.post {
                  webView?.evaluateJavascript(
                      "if (window.onNativeAudioEnded) { window.onNativeAudioEnded(); }", null)
                }
              } catch (e: Exception) {
                Log.e("SoundWave", "Error in onCompletion: ${e.message}")
              }
            }

            player.setOnErrorListener { _, what, extra ->
              try {
                if (mediaPlayer != player || myGen != nativePlayGeneration) return@setOnErrorListener true
                liveRadioPrepareTimeoutJob?.cancel()
                liveRadioPrepareTimeoutJob = null
                isNativePrepared = false
                isAudioPlaying = false
                progressJob?.cancel()
                Log.e("SoundWave", "MediaPlayer error: what=$what, extra=$extra")
                notifyNativeAudioError(what, extra)
              } catch (_: Exception) {}
              true
            }

            player.prepareAsync()
            if (isLiveStream) {
              liveRadioPrepareTimeoutJob?.cancel()
              liveRadioPrepareTimeoutJob = lifecycleScope.launch(Dispatchers.Main) {
                delay(6500)
                if (mediaPlayer == player && myGen == nativePlayGeneration && !isNativePrepared) {
                  Log.w("SoundWaveRadio", "MediaPlayer prepareAsync timed out after 6500ms: $resolvedStreamUrl")
                  stopAndReleaseMediaPlayer()
                  notifyNativeAudioError(-1004, -1)
                }
              }
            }
          } catch (e: Exception) {
            Log.e("SoundWave", "Error setting up MediaPlayer: ${e.message}")
            stopAndReleaseMediaPlayer()
            notifyNativeAudioError(1, -1)
          }
        }
      }
      return true
    }

    private fun notifyNativeAudioError(what: Int, extra: Int) {
      webView?.post {
        webView?.evaluateJavascript(
            "if (window.onNativeAudioError) { window.onNativeAudioError($what, $extra); }", null)
      }
    }

    private fun startNativeProgressUpdater() {
      progressJob?.cancel()
      progressJob = lifecycleScope.launch(Dispatchers.Main) {
        while (isActive) {
          try {
            val mp = mediaPlayer
            if (mp == null || !isNativePrepared || !mp.isPlaying || nativePauseRequested) break
            val cur = mp.currentPosition / 1000.0
            val total = mp.duration / 1000.0
            webView?.evaluateJavascript(
                "if (window.onNativeAudioProgress) { window.onNativeAudioProgress($cur, $total); }",
                null)
          } catch (_: Exception) {
            break
          }
          delay(250)
        }
      }
    }

    @JavascriptInterface
    fun pauseAudioNative() {
      nativePauseRequested = true
      isAudioPlaying = false
      progressJob?.cancel()
      val pauseAction = Runnable {
        try {
          progressJob?.cancel()
          mediaPlayer?.let { mp ->
            if (isNativePrepared && mp.isPlaying) {
              mp.pause()
            }
          }
        } catch (_: Exception) {}
      }
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
        pauseAction.run()
      } else {
        runOnUiThread(pauseAction)
      }
    }

    @JavascriptInterface
    fun resumeAudioNative() {
      nativePauseRequested = false
      mediaServiceStoppedByUser = false
      val resumeAction = Runnable {
        try {
          val mp = mediaPlayer
          if (mp != null && isNativePrepared) {
            requestAudioFocus()
            mp.start()
            isAudioPlaying = true
            startNativeProgressUpdater()
          }
        } catch (_: Exception) {}
      }
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
        resumeAction.run()
      } else {
        runOnUiThread(resumeAction)
      }
    }

    @JavascriptInterface
    fun stopAudioNative() {
      nativePlayGeneration++
      nativePauseRequested = true
      isNativePrepared = false
      isAudioPlaying = false
      playAudioJob?.cancel()
      progressJob?.cancel()
      liveRadioPrepareTimeoutJob?.cancel()
      liveRadioPrepareTimeoutJob = null
      val stopAction = Runnable {
        stopAndReleaseMediaPlayer()
        abandonAudioFocus()
      }
      if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
        stopAction.run()
      } else {
        runOnUiThread(stopAction)
      }
    }

    @JavascriptInterface
    fun seekAudioNative(seconds: Float) {
      runOnUiThread {
        try {
          val msec = (seconds * 1000).toInt()
          mediaPlayer?.let { mp ->
            if (isNativePrepared) {
              if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                mp.seekTo(msec.toLong(), android.media.MediaPlayer.SEEK_CLOSEST)
              } else {
                mp.seekTo(msec)
              }
            }
          }
        } catch (_: Exception) {}
      }
    }

    @JavascriptInterface
    fun setVolumeNative(volume: Float) {
      runOnUiThread {
        try {
          mediaPlayer?.setVolume(volume, volume)
        } catch (_: Exception) {}
      }
    }

    @JavascriptInterface
    fun isNativeAudioPlaying(): Boolean {
      return try {
        isNativePrepared && mediaPlayer?.isPlaying == true
      } catch (_: Exception) {
        false
      }
    }

    private val pendingOfflineWrites = ConcurrentHashMap<String, java.io.BufferedOutputStream>()
    private val pendingOfflineTempFiles = ConcurrentHashMap<String, File>()
    private val pendingOfflineFinalFiles = ConcurrentHashMap<String, File>()

    @JavascriptInterface
    fun beginOfflineAudioWrite(trackId: String, fileName: String): Boolean {
      return try {
        val offlineDir = File(filesDir, "offline_audio")
        if (!offlineDir.exists()) offlineDir.mkdirs()

        val safeId = trackId.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifEmpty { "track_${System.currentTimeMillis()}" }
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifEmpty { "audio.mp3" }
        val truncatedName = if (safeName.length > 80) safeName.takeLast(80) else safeName
        val finalFile = File(offlineDir, "${safeId}_$truncatedName")
        val tempFile = File(offlineDir, "${safeId}_$truncatedName.tmp")

        try { pendingOfflineWrites.remove(trackId)?.close() } catch (_: Exception) {}
        if (tempFile.exists()) tempFile.delete()

        val bos = java.io.BufferedOutputStream(FileOutputStream(tempFile, false), 65536)
        pendingOfflineWrites[trackId] = bos
        pendingOfflineTempFiles[trackId] = tempFile
        pendingOfflineFinalFiles[trackId] = finalFile
        true
      } catch (e: Exception) {
        Log.w("SoundWaveOffline", "beginOfflineAudioWrite error: ${e.message}")
        false
      }
    }

    @JavascriptInterface
    fun appendOfflineAudioChunk(trackId: String, base64Chunk: String): Boolean {
      return try {
        val bos = pendingOfflineWrites[trackId] ?: return false
        val bytes = android.util.Base64.decode(base64Chunk, android.util.Base64.DEFAULT)
        if (bytes.isNotEmpty()) {
          bos.write(bytes)
        }
        true
      } catch (e: Exception) {
        Log.w("SoundWaveOffline", "appendOfflineAudioChunk error: ${e.message}")
        false
      }
    }

    @JavascriptInterface
    fun finishOfflineAudioWrite(trackId: String): String {
      val bos = pendingOfflineWrites.remove(trackId)
      val tempFile = pendingOfflineTempFiles.remove(trackId)
      val finalFile = pendingOfflineFinalFiles.remove(trackId)
      return try {
        bos?.flush()
        bos?.close()
        if (tempFile == null || finalFile == null || !tempFile.exists() || tempFile.length() < 1024L) {
          try { tempFile?.delete() } catch (_: Exception) {}
          return ""
        }
        if (finalFile.exists()) finalFile.delete()
        val moved = tempFile.renameTo(finalFile)
        if (!moved) {
          tempFile.copyTo(finalFile, overwrite = true)
          tempFile.delete()
        }
        if (finalFile.exists() && finalFile.length() >= 1024L) finalFile.absolutePath else ""
      } catch (e: Exception) {
        Log.w("SoundWaveOffline", "finishOfflineAudioWrite error: ${e.message}")
        try { tempFile?.delete() } catch (_: Exception) {}
        ""
      }
    }

    private val pendingPublicWrites = ConcurrentHashMap<String, java.io.BufferedOutputStream>()
    private val pendingPublicTempFiles = ConcurrentHashMap<String, File>()
    private val pendingPublicFinalFiles = ConcurrentHashMap<String, File>()

    @JavascriptInterface
    fun beginPublicAudioDownloadWrite(fileName: String): Boolean {
      return try {
        val soundWaveSubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SoundWave")
        if (!soundWaveSubDir.exists()) soundWaveSubDir.mkdirs()

        val cleanBase = fileName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { "audio_${System.currentTimeMillis()}.mp3" }
        val finalFile = File(soundWaveSubDir, cleanBase)
        val tempFile = File(soundWaveSubDir, "$cleanBase.tmp")

        try { pendingPublicWrites.remove(cleanBase)?.close() } catch (_: Exception) {}
        if (tempFile.exists()) tempFile.delete()

        val bos = java.io.BufferedOutputStream(FileOutputStream(tempFile, false), 65536)
        pendingPublicWrites[cleanBase] = bos
        pendingPublicTempFiles[cleanBase] = tempFile
        pendingPublicFinalFiles[cleanBase] = finalFile
        true
      } catch (e: Exception) {
        Log.w("SoundWave", "beginPublicAudioDownloadWrite error: ${e.message}")
        false
      }
    }

    @JavascriptInterface
    fun appendPublicAudioDownloadChunk(fileName: String, base64Chunk: String): Boolean {
      return try {
        val cleanBase = fileName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { "audio_${System.currentTimeMillis()}.mp3" }
        val bos = pendingPublicWrites[cleanBase] ?: return false
        val bytes = android.util.Base64.decode(base64Chunk, android.util.Base64.DEFAULT)
        if (bytes.isNotEmpty()) {
          bos.write(bytes)
        }
        true
      } catch (_: Exception) {
        false
      }
    }

    @JavascriptInterface
    fun finishPublicAudioDownloadWrite(fileName: String): String {
      val cleanBase = fileName
          .replace(Regex("[\\\\/:*?\"<>|]"), "_")
          .replace(Regex("\\s+"), " ")
          .trim()
          .ifEmpty { "audio_${System.currentTimeMillis()}.mp3" }
      val bos = pendingPublicWrites.remove(cleanBase)
      val tempFile = pendingPublicTempFiles.remove(cleanBase)
      val finalFile = pendingPublicFinalFiles.remove(cleanBase)
      return try {
        bos?.flush()
        bos?.close()
        if (tempFile == null || finalFile == null || !tempFile.exists() || tempFile.length() < 1024L) {
          try { tempFile?.delete() } catch (_: Exception) {}
          return ""
        }
        if (finalFile.exists()) finalFile.delete()
        val moved = tempFile.renameTo(finalFile)
        if (!moved) {
          tempFile.copyTo(finalFile, overwrite = true)
          tempFile.delete()
        }
        android.media.MediaScannerConnection.scanFile(
            applicationContext,
            arrayOf(finalFile.absolutePath),
            arrayOf(if (finalFile.name.endsWith(".flac", true)) "audio/flac" else "audio/mpeg"),
            null
        )
        runOnUiThread {
          Toast.makeText(this@MainActivity, "📁 Salvo com sucesso em Download/SoundWave: ${finalFile.name}", Toast.LENGTH_LONG).show()
        }
        val quotedName = JSONObject.quote(finalFile.name)
        val quotedPath = JSONObject.quote(finalFile.absolutePath)
        webView?.post {
          webView?.evaluateJavascript(
              "if (window.onNativeDownloadRegistered) { window.onNativeDownloadRegistered($quotedName, $quotedPath); }",
              null)
        }
        finalFile.absolutePath
      } catch (e: Exception) {
        Log.w("SoundWave", "finishPublicAudioDownloadWrite error: ${e.message}")
        try { tempFile?.delete() } catch (_: Exception) {}
        ""
      }
    }

    @JavascriptInterface
    fun offlineAudioFileExists(path: String): Boolean {
      if (path.isBlank()) return false
      return try {
        val cleanPath = if (path.startsWith("file://")) Uri.parse(path).path ?: path.removePrefix("file://") else path
        val file = File(cleanPath)
        file.exists() && file.canRead() && file.length() >= 1024L
      } catch (_: Exception) {
        false
      }
    }

    @JavascriptInterface
    fun deleteOfflineAudioFileNative(path: String): Boolean {
      if (path.isBlank()) return false
      return try {
        val offlineDir = File(filesDir, "offline_audio").canonicalFile
        val cleanPath = if (path.startsWith("file://")) Uri.parse(path).path ?: path.removePrefix("file://") else path
        val target = File(cleanPath).canonicalFile
        if (target.path.startsWith(offlineDir.path) && target.exists()) {
          target.delete()
        } else {
          false
        }
      } catch (_: Exception) {
        false
      }
    }

    @JavascriptInterface
    fun openTorrentClient(magnetUri: String) {
      runOnUiThread { handleMagnetUrl(magnetUri) }
    }

    @JavascriptInterface
    fun showToast(message: String) {
      runOnUiThread { Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun updatePlaybackMetadata(
        title: String,
        artist: String,
        isPlaying: Boolean,
        coverUrl: String,
        durationSecs: Double,
        currentSecs: Double
    ) {
      currentTrackTitle = title.ifEmpty { "SoundWave" }
      currentTrackArtist = artist.ifEmpty { "Música" }
      if (isPlaying) {
        mediaServiceStoppedByUser = false
      }
      if (mediaServiceStoppedByUser && !isPlaying) {
        isAudioPlaying = false
        return
      }
      isAudioPlaying = isPlaying
      currentCoverUrl = coverUrl
      val durMs = (durationSecs * 1000).toLong()
      val posMs = (currentSecs * 1000).toLong()

      runOnUiThread {
        if (mediaServiceStoppedByUser && !isPlaying) return@runOnUiThread
        val now = android.os.SystemClock.elapsedRealtime()
        val normalizedCover = coverUrl.ifEmpty { "" }
        val metaChanged =
            currentTrackTitle != lastDispatchedTitle ||
                currentTrackArtist != lastDispatchedArtist ||
                isPlaying != lastDispatchedPlaying ||
                normalizedCover != lastDispatchedCover ||
                kotlin.math.abs(durMs - lastDispatchedDurationMs) > 1500L
        val posJumped = kotlin.math.abs(posMs - lastDispatchedPosMs) > 4000L
        val elapsedMs = now - lastDispatchedAtMs
        if (!metaChanged && !posJumped && elapsedMs < 15000L && MusicPlaybackService.isServiceRunning) {
          return@runOnUiThread
        }
        // Avoid spinning up service repeatedly if nothing changed and paused
        if (!isPlaying && !MusicPlaybackService.isServiceRunning) {
          return@runOnUiThread
        }
        lastDispatchedTitle = currentTrackTitle
        lastDispatchedArtist = currentTrackArtist
        lastDispatchedPlaying = isPlaying
        lastDispatchedCover = normalizedCover
        lastDispatchedDurationMs = durMs
        lastDispatchedPosMs = posMs
        lastDispatchedAtMs = now

        if (isNotificationsPrefEnabled()) {
          MusicPlaybackService.startOrUpdate(
              this@MainActivity,
              currentTrackTitle,
              currentTrackArtist,
              isPlaying,
              coverUrl.ifEmpty { null },
              durMs,
              posMs
          )
        } else {
          MusicPlaybackService.stop(this@MainActivity)
        }
        if (FloatingBubbleService.isBubbleShowing) {
          FloatingBubbleService.update(
              this@MainActivity,
              currentTrackTitle,
              isPlaying,
              coverUrl.ifEmpty { null }
          )
        }
      }
    }

    @JavascriptInterface
    fun stopPlaybackService() {
      mediaServiceStoppedByUser = true
      isAudioPlaying = false
      lastDispatchedPlaying = false
      lastDispatchedAtMs = 0L
      runOnUiThread {
        MusicPlaybackService.stop(this@MainActivity)
        FloatingBubbleService.hide(this@MainActivity)
      }
    }

    @JavascriptInterface
    fun requestOverlayPermission() {
      runOnUiThread {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
          if (!android.provider.Settings.canDrawOverlays(this@MainActivity)) {
            Toast.makeText(
                this@MainActivity,
                "Ative a permissão 'Aparecer sobre outros apps' para o balão flutuante",
                Toast.LENGTH_LONG
            ).show()
            try {
              val intent = Intent(
                  android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                  Uri.parse("package:$packageName")
              )
              startActivity(intent)
            } catch (_: Exception) {
              val intent = Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
              startActivity(intent)
            }
          } else {
            Toast.makeText(this@MainActivity, "Balão flutuante ativo!", Toast.LENGTH_SHORT).show()
            FloatingBubbleService.show(
                this@MainActivity,
                currentTrackTitle,
                isAudioPlaying,
                currentCoverUrl.ifEmpty { null }
            )
          }
        }
      }
    }

    @JavascriptInterface
    fun isOverlayPermissionGranted(): Boolean {
      return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
        android.provider.Settings.canDrawOverlays(this@MainActivity)
      } else {
        true
      }
    }

    @JavascriptInterface
    fun toggleFloatingBubble(): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      val hasOverlayPerm = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
        android.provider.Settings.canDrawOverlays(this@MainActivity)
      } else true

      if (!hasOverlayPerm) {
        prefs.edit().putBoolean("floating_bubble_enabled", true).apply()
        runOnUiThread {
          requestOverlayPermission()
        }
        return true
      }

      val current = prefs.getBoolean("floating_bubble_enabled", true)
      val newState = !current
      prefs.edit().putBoolean("floating_bubble_enabled", newState).apply()
      runOnUiThread {
        if (newState) {
          Toast.makeText(this@MainActivity, "Balão flutuante ativado! Aparecerá ao sair do app.", Toast.LENGTH_SHORT).show()
        } else {
          FloatingBubbleService.hide(this@MainActivity)
          Toast.makeText(this@MainActivity, "Balão flutuante desativado.", Toast.LENGTH_SHORT).show()
        }
      }
      return newState
    }

    @JavascriptInterface
    fun isFloatingBubbleEnabled(): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      return prefs.getBoolean("floating_bubble_enabled", true)
    }

    @JavascriptInterface
    fun setPersistentPlaybackEnabled(enabled: Boolean): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      prefs.edit().putBoolean("persistent_playback_enabled", enabled).apply()
      if (enabled) {
        runOnUiThread {
          try {
            torrentBridge.setVolumeNative(1.0f)
          } catch (_: Exception) {}
        }
      }
      return enabled
    }

    @JavascriptInterface
    fun isPersistentPlaybackEnabled(): Boolean {
      return isPersistentPlaybackPrefEnabled()
    }

    @JavascriptInterface
    fun setNotificationsEnabled(enabled: Boolean): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      prefs.edit().putBoolean("notifications_enabled", enabled).apply()
      runOnUiThread {
        if (!enabled) {
          MusicPlaybackService.stop(this@MainActivity)
        } else {
          if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                this@MainActivity,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
              try {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
              } catch (_: Exception) {}
            }
          }
          if (isAudioPlaying && !mediaServiceStoppedByUser) {
            MusicPlaybackService.startOrUpdate(
                this@MainActivity,
                currentTrackTitle,
                currentTrackArtist,
                true,
                currentCoverUrl.ifEmpty { null }
            )
          }
        }
      }
      return enabled
    }

    @JavascriptInterface
    fun isNotificationsEnabled(): Boolean {
      return isNotificationsPrefEnabled()
    }

    @JavascriptInterface
    fun setAudioCacheEnabled(enabled: Boolean): Boolean {
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      prefs.edit().putBoolean("audio_cache_enabled", enabled).apply()
      return enabled
    }

    @JavascriptInterface
    fun isAudioCacheEnabled(): Boolean {
      return isAudioCachePrefEnabled()
    }

    @JavascriptInterface
    fun setAudioCachePrefetchMode(mode: String): String {
      val normalized = when (mode.trim().lowercase()) {
        "wifi_mobile", "all" -> "wifi_mobile"
        "off", "none" -> "off"
        else -> "wifi_only"
      }
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      prefs.edit().putString("audio_cache_prefetch_mode", normalized).apply()
      return normalized
    }

    @JavascriptInterface
    fun getAudioCachePrefetchMode(): String {
      return getAudioCachePrefetchModePref()
    }

    @JavascriptInterface
    fun setAudioCacheMaxMb(maxMb: Int): Int {
      val clamped = maxMb.coerceIn(100, 10240)
      val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
      prefs.edit().putInt("audio_cache_max_mb", clamped).apply()
      lifecycleScope.launch(Dispatchers.IO) {
        pruneAudioStreamCache()
      }
      return clamped
    }

    @JavascriptInterface
    fun getAudioCacheMaxMb(): Int {
      return getAudioCacheMaxMbPref()
    }

    @JavascriptInterface
    fun getCacheSizeBytes(): Long {
      return try {
        computeDirSizeBytes(cacheDir)
      } catch (_: Exception) {
        0L
      }
    }

    @JavascriptInterface
    fun clearAppCache(): Long {
      return try {
        clearDirContents(cacheDir)
        runOnUiThread {
          try {
            webView?.clearCache(true)
          } catch (_: Exception) {}
        }
        computeDirSizeBytes(cacheDir)
      } catch (_: Exception) {
        0L
      }
    }

    @JavascriptInterface
    fun prefetchAudioUrl(url: String): Boolean {
      if (!isAudioCachePrefEnabled()) return false
      val mode = getAudioCachePrefetchModePref()
      if (mode == "off") return false
      val netType = getNetworkType()
      if (netType == "none") return false
      if (mode == "wifi_only" && netType != "wifi") return false
      if (!url.startsWith("http://") && !url.startsWith("https://")) return false
      if (url.contains("soundwave.app/yt_embed") || url.contains("googlevideo.com")) return false
      val hash = Math.abs(url.hashCode())
      val ext = if (url.contains(".m4a", true)) ".m4a" else ".mp3"
      val cacheFile = File(cacheDir, "audio_full_$hash$ext")
      if (cacheFile.exists() && cacheFile.length() > 50000) return true
      cacheStreamAudioInBackground(url, cacheFile)
      return true
    }
    @JavascriptInterface
    fun minimizeAppToBackground() {
      runOnUiThread {
        moveTaskToBack(true)
      }
    }

    @JavascriptInterface
    fun checkForAppUpdateAsync(callbackId: String, customRepo: String? = null) {
      lifecycleScope.launch(Dispatchers.IO) {
        try {
          val updateInfo = AppUpdateManager.checkForUpdate(this@MainActivity, customRepo)
          val json = org.json.JSONObject().apply {
            put("hasUpdate", updateInfo.hasUpdate)
            put("currentVersionName", updateInfo.currentVersionName)
            put("currentVersionCode", updateInfo.currentVersionCode)
            put("latestVersionName", updateInfo.latestVersionName)
            put("latestVersionCode", updateInfo.latestVersionCode)
            put("downloadUrl", updateInfo.downloadUrl)
            put("changelog", updateInfo.changelog)
            put("releaseName", updateInfo.releaseName)
            put("publishedAt", updateInfo.publishedAt)
            put("repoName", updateInfo.repoName)
            put("statusMessage", updateInfo.statusMessage)
            put("statusReason", updateInfo.statusReason)
            put("apkAvailableUrl", updateInfo.apkAvailableUrl)
          }
          val quotedJson = org.json.JSONObject.quote(json.toString())
          runOnUiThread {
            webView?.evaluateJavascript(
                "if (window._updateCallbacks && window._updateCallbacks['$callbackId']) { window._updateCallbacks['$callbackId']($quotedJson); }",
                null
            )
          }
        } catch (e: Exception) {
          Log.w("MainActivity", "Error in checkForAppUpdateAsync: ${e.message}")
          val fallbackJson = org.json.JSONObject().apply {
            put("hasUpdate", false)
            put("error", e.message ?: "Falha ao verificar atualização")
          }.toString()
          val quotedFallback = org.json.JSONObject.quote(fallbackJson)
          runOnUiThread {
            webView?.evaluateJavascript(
                "if (window._updateCallbacks && window._updateCallbacks['$callbackId']) { window._updateCallbacks['$callbackId']($quotedFallback); }",
                null
            )
          }
        }
      }
    }

    @JavascriptInterface
    fun startAppUpdateDownload(apkUrl: String) {
      lifecycleScope.launch(Dispatchers.IO) {
        AppUpdateManager.downloadAndInstall(
            this@MainActivity,
            apkUrl,
            onProgress = { percent ->
              runOnUiThread {
                webView?.evaluateJavascript(
                    "if (typeof window.onUpdateDownloadProgress === 'function') { window.onUpdateDownloadProgress($percent); }",
                    null
                )
              }
            },
            onSuccess = {
              runOnUiThread {
                webView?.evaluateJavascript(
                    "if (typeof window.onUpdateDownloadComplete === 'function') { window.onUpdateDownloadComplete(); }",
                    null
                )
              }
            },
            onError = { errMsg ->
              val quotedErr = org.json.JSONObject.quote(errMsg)
              runOnUiThread {
                webView?.evaluateJavascript(
                    "if (typeof window.onUpdateDownloadError === 'function') { window.onUpdateDownloadError($quotedErr); }",
                    null
                )
              }
            }
        )
      }
    }

    @JavascriptInterface
    fun getAppVersionInfo(): String {
      val repo = AppUpdateManager.getGitHubRepo(this@MainActivity)
      return org.json.JSONObject().apply {
        put("versionName", BuildConfig.VERSION_NAME)
        put("versionCode", BuildConfig.VERSION_CODE)
        put("githubRepo", repo)
      }.toString()
    }

    @JavascriptInterface
    fun setGitHubUpdateRepo(repo: String): Boolean {
      AppUpdateManager.setGitHubRepo(this@MainActivity, repo)
      return true
    }
  }

  /**
   * Custom WebView that keeps Chromium media decoders and JS timers active in the background
   * ONLY when YouTube IFrame or HTML5 audio is actively playing in the background.
   * When paused or playing via native MediaPlayer (MusicPlaybackService), allows Chromium to
   * suspend rendering/timers normally to prevent overheating and battery drain.
   */
  private inner class BackgroundAudioWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
      if (visibility != android.view.View.VISIBLE && webAudioKeepAliveRequired) {
        super.onWindowVisibilityChanged(android.view.View.VISIBLE)
      } else {
        super.onWindowVisibilityChanged(visibility)
      }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
      if (!hasWindowFocus && webAudioKeepAliveRequired) {
        super.onWindowFocusChanged(true)
      } else {
        super.onWindowFocusChanged(hasWindowFocus)
      }
    }
  }

  fun getNetworkType(): String {
    try {
      val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return "none"
      val network = cm.activeNetwork ?: return "none"
      val capabilities = cm.getNetworkCapabilities(network) ?: return "none"
      if (!capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
        return "none"
      }
      return when {
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
        capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "wifi"
        else -> "none"
      }
    } catch (_: Exception) {
      return "none"
    }
  }

  fun notifyNetworkTypeToWebView() {
    val type = getNetworkType()
    runOnUiThread {
      webView?.evaluateJavascript(
          "(function() { if (typeof window.onNetworkTypeChanged === 'function') { window.onNetworkTypeChanged('$type'); } })()", null
      )
    }
  }

  private var networkCallbackRegistered = false
  private fun setupNetworkMonitor() {
    if (networkCallbackRegistered) return
    try {
      val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
      cm?.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
          notifyNetworkTypeToWebView()
        }
        override fun onLost(network: android.net.Network) {
          notifyNetworkTypeToWebView()
        }
        override fun onCapabilitiesChanged(
            network: android.net.Network,
            networkCapabilities: android.net.NetworkCapabilities
        ) {
          notifyNetworkTypeToWebView()
        }
      })
      networkCallbackRegistered = true
    } catch (e: Exception) {
      Log.w("MainActivity", "Failed to register network callback: ${e.message}")
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    instance = this
    tvModeActive = resolveEffectiveTvMode()

    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
      if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
          android.content.pm.PackageManager.PERMISSION_GRANTED) {
        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
      }
    }

    window.decorView.setBackgroundColor(android.graphics.Color.parseColor("#0a0a0d"))
    container = FrameLayout(this)
    container.setBackgroundColor(android.graphics.Color.parseColor("#0a0a0d"))
    setContentView(container)

    // Handle edge-to-edge window insets (zero padding during immersive fullscreen video)
    ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
      if (isVideoImmersiveFullscreen) {
        view.setPadding(0, 0, 0, 0)
      } else {
        val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        view.setPadding(0, systemBars.top, 0, systemBars.bottom)
      }
      insets
    }

    // Back button handling: collapse expanded modal to mini-player or minimize app to background without stopping music
    onBackPressedDispatcher.addCallback(
        this,
        object : OnBackPressedCallback(true) {
          override fun handleOnBackPressed() {
            if (customVideoView != null) {
              hideCustomVideoView()
              return
            }
            val wv = webView
            if (wv != null) {
              wv.evaluateJavascript(
                  "(function() { return (typeof window.handleAndroidBackButton === 'function') ? window.handleAndroidBackButton() : false; })()"
              ) { result ->
                if (result != "true") {
                  moveTaskToBack(true)
                }
              }
            } else {
              moveTaskToBack(true)
            }
          }
        })

    setupNetworkMonitor()
    setupWebView()
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun setupWebView() {
    // Clean up previous WebView if needed
    webView?.let {
      container.removeView(it)
      it.destroy()
    }

    val newWebView = BackgroundAudioWebView(this)
    newWebView.setBackgroundColor(android.graphics.Color.parseColor("#0a0a0d"))
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
      try {
        newWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
      } catch (_: Exception) {}
    }
    webView = newWebView
    container.addView(
        newWebView,
        FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

    newWebView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      databaseEnabled = true
      allowFileAccess = true
      allowContentAccess = true
      @Suppress("DEPRECATION")
      allowFileAccessFromFileURLs = true
      @Suppress("DEPRECATION")
      allowUniversalAccessFromFileURLs = true
      mediaPlaybackRequiresUserGesture = false
      mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
      cacheMode = WebSettings.LOAD_DEFAULT
      loadWithOverviewMode = true
      useWideViewPort = true
      displayZoomControls = false
      builtInZoomControls = false
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
        offscreenPreRaster = true
      }
    }

    // Bridge for torrent actions
    newWebView.addJavascriptInterface(torrentBridge, "AndroidTorrentBridge")

    newWebView.webChromeClient =
        object : WebChromeClient() {
          override fun onJsAlert(
              view: WebView?,
              url: String?,
              message: String?,
              result: JsResult?
          ): Boolean {
            if (isFinishing || isDestroyed) {
              result?.cancel()
              return true
            }
            AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("SoundWave")
                .setMessage(message ?: "")
                .setPositiveButton("OK") { _, _ -> result?.confirm() }
                .setOnCancelListener { result?.cancel() }
                .show()
            return true
          }

          override fun onJsConfirm(
              view: WebView?,
              url: String?,
              message: String?,
              result: JsResult?
          ): Boolean {
            if (isFinishing || isDestroyed) {
              result?.cancel()
              return true
            }
            AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("SoundWave")
                .setMessage(message ?: "")
                .setPositiveButton("Confirmar") { _, _ -> result?.confirm() }
                .setNegativeButton("Cancelar") { _, _ -> result?.cancel() }
                .setOnCancelListener { result?.cancel() }
                .show()
            return true
          }

          override fun onShowFileChooser(
              view: WebView?,
              filePathCallback: ValueCallback<Array<Uri>>?,
              fileChooserParams: FileChooserParams?
          ): Boolean {
            this@MainActivity.filePathCallback?.onReceiveValue(null)
            this@MainActivity.filePathCallback = filePathCallback

            try {
              val intent =
                  fileChooserParams?.createIntent()
                      ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "audio/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addCategory(Intent.CATEGORY_OPENABLE)
                      }
              intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
              fileChooserLauncher.launch(intent)
              return true
            } catch (e: Exception) {
              this@MainActivity.filePathCallback?.onReceiveValue(null)
              this@MainActivity.filePathCallback = null
              Toast.makeText(
                      this@MainActivity,
                      "Erro ao abrir seletor de arquivos: ${e.message}",
                      Toast.LENGTH_SHORT)
                  .show()
              return false
            }
          }

          override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null) {
              callback?.onCustomViewHidden()
              return
            }
            if (customVideoView != null) {
              callback?.onCustomViewHidden()
              return
            }
            customVideoView = view
            customVideoCallback = callback
            webView?.visibility = View.GONE
            container.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            try {
              requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } catch (_: Exception) {}
          }

          override fun onHideCustomView() {
            hideCustomVideoView()
          }
        }

    newWebView.webViewClient =
        object : WebViewClient() {
          override fun shouldOverrideUrlLoading(
              view: WebView?,
              request: WebResourceRequest?
          ): Boolean {
            val url = request?.url?.toString() ?: return false
            if (url.startsWith("magnet:")) {
              handleMagnetUrl(url)
              return true
            }
            val lower = url.lowercase()
            // Bloqueia redirecionamentos vindos de iframes (evita abrir o app/site do YouTube ao tocar no vídeo)
            if (request.isForMainFrame == false &&
                (lower.contains("youtube.com") || lower.contains("youtu.be") ||
                    lower.startsWith("vnd.youtube:") || lower.startsWith("intent:"))) {
              return true
            }
            if (lower.startsWith("vnd.youtube:") || lower.startsWith("intent://www.youtube.com") || lower.startsWith("intent://youtu.be")) {
              return true
            }
            return false
          }

          @Deprecated("Deprecated in Java")
          override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
            if (url != null) {
              if (url.startsWith("magnet:")) {
                handleMagnetUrl(url)
                return true
              }
              val lower = url.lowercase()
              if (lower.startsWith("vnd.youtube:") || lower.startsWith("intent://www.youtube.com") || lower.startsWith("intent://youtu.be")) {
                return true
              }
            }
            return false
          }

          override fun shouldInterceptRequest(
              view: WebView?,
              request: WebResourceRequest?
          ): WebResourceResponse? {
            val url = request?.url?.toString() ?: return null

            if (url.startsWith("https://soundwave.app/yt_embed") || url.startsWith("http://soundwave.app/yt_embed")) {
              val videoId = (request.url.getQueryParameter("v") ?: "").replace(Regex("[^a-zA-Z0-9_-]"), "")
              val reqQuality = request.url.getQueryParameter("quality") ?: "tiny"
              val targetVq = if (reqQuality == "tiny" || reqQuality == "small" || reqQuality == "144p") "tiny" else "hd720"
              val embedSource = if (request.url.getQueryParameter("source") == "podcast") "podcast" else "music"
              // Isola totalmente a interface/links do YouTube em músicas e podcasts (controles próprios do SoundWave)
              val controlsInt = 0
              val fsInt = 0
              val disableKbInt = 1
              val pointerCss = "none"
              val blockerDiv = """<div id="ytTouchShield" style="position:fixed;inset:0;z-index:9999;background:transparent;pointer-events:auto;"></div>"""
              val embedHtml = """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                  <meta name="referrer" content="strict-origin-when-cross-origin">
                  <script>
                    // Manter o player do YouTube ativo em segundo plano mesmo quando o app é minimizado
                    (function() {
                      try {
                        Object.defineProperty(document, 'hidden', { get: function() { return false; }, configurable: true });
                        Object.defineProperty(document, 'webkitHidden', { get: function() { return false; }, configurable: true });
                        Object.defineProperty(document, 'visibilityState', { get: function() { return 'visible'; }, configurable: true });
                        Object.defineProperty(document, 'webkitVisibilityState', { get: function() { return 'visible'; }, configurable: true });
                        var origDocAdd = document.addEventListener.bind(document);
                        document.addEventListener = function(type, listener, options) {
                          if (type === 'visibilitychange' || type === 'webkitvisibilitychange' || type === 'pagehide') {
                            return;
                          }
                          return origDocAdd(type, listener, options);
                        };
                        var origWinAdd = window.addEventListener.bind(window);
                        window.addEventListener = function(type, listener, options) {
                          if (type === 'pagehide' || type === 'blur') {
                            return;
                          }
                          return origWinAdd(type, listener, options);
                        };
                      } catch (e) {}
                    })();
                  </script>
                  <style>
                    * { margin: 0; padding: 0; box-sizing: border-box; }
                    html, body { width: 100%; height: 100%; background: #000; overflow: hidden; pointer-events: $pointerCss; user-select: none; -webkit-user-select: none; }
                    #ytplayer { width: 100%; height: 100%; border: none; pointer-events: $pointerCss; }
                  </style>
                </head>
                <body>
                  <div id="ytplayer"></div>
                  $blockerDiv
                  <script>
                    var player = null;
                    var progressTimer = null;
                    var initialVideoId = "$videoId";
                    var targetQuality = "$targetVq";
                    var embedSource = "$embedSource";
                    var userPaused = false;
                    var isBackgroundMode = false;
                    var bgAutoResumeCount = 0;
                    var lastBgAutoResumeAt = 0;

                    function notifyParent(payload) {
                      try {
                        if (embedSource && !payload.source) payload.source = embedSource;
                        window.parent.postMessage(JSON.stringify(payload), "*");
                      } catch (e) {}
                    }

                    function disableYouTubeCaptions(targetPlayer) {
                      try {
                        if (targetPlayer && typeof targetPlayer.unloadModule === 'function') {
                          targetPlayer.unloadModule('captions');
                          targetPlayer.unloadModule('cc');
                        }
                      } catch (e) {}
                    }

                    function startTimer() {
                      stopTimer();
                      var intervalMs = isBackgroundMode ? 1500 : 500;
                      progressTimer = setInterval(function() {
                        if (userPaused) {
                          stopTimer();
                          return;
                        }
                        if (player && typeof player.getCurrentTime === 'function') {
                          var cur = player.getCurrentTime() || 0;
                          var dur = player.getDuration() || 0;
                          notifyParent({ type: 'yt_progress', current: cur, duration: dur });
                        }
                      }, intervalMs);
                    }

                    function stopTimer() {
                      if (progressTimer) {
                        clearInterval(progressTimer);
                        progressTimer = null;
                      }
                    }

                    var tag = document.createElement('script');
                    tag.src = "https://www.youtube.com/iframe_api";
                    var firstScriptTag = document.getElementsByTagName('script')[0];
                    firstScriptTag.parentNode.insertBefore(tag, firstScriptTag);

                    function onYouTubeIframeAPIReady() {
                      player = new YT.Player('ytplayer', {
                        width: '100%',
                        height: '100%',
                        videoId: initialVideoId,
                        playerVars: {
                          autoplay: 1,
                          playsinline: 1,
                          controls: $controlsInt,
                          disablekb: $disableKbInt,
                          fs: $fsInt,
                          iv_load_policy: 3,
                          cc_load_policy: 0,
                          rel: 0,
                          modestbranding: 1,
                          enablejsapi: 1,
                          vq: targetQuality,
                          origin: 'https://soundwave.app'
                        },
                        events: {
                          onReady: function(event) {
                            disableYouTubeCaptions(event.target);
                            notifyParent({ type: 'yt_ready', duration: event.target.getDuration() || 0 });
                            try {
                              if (typeof event.target.setPlaybackQuality === 'function') {
                                event.target.setPlaybackQuality(targetQuality);
                              }
                            } catch (e) {}
                            if (userPaused) {
                              stopTimer();
                              try { event.target.pauseVideo(); } catch (e) {}
                              notifyParent({
                                type: 'yt_state',
                                state: 'paused',
                                isPlaying: false,
                                duration: event.target.getDuration() || 0,
                                current: 0
                              });
                              return;
                            }
                            try { event.target.playVideo(); } catch (e) {}
                            startTimer();
                          },
                          onApiChange: function(event) {
                            disableYouTubeCaptions(event.target);
                          },
                          onStateChange: function(event) {
                            if (event.data === YT.PlayerState.PLAYING) {
                              if (userPaused) {
                                stopTimer();
                                try { event.target.pauseVideo(); } catch (e) {}
                                return;
                              }
                              bgAutoResumeCount = 0;
                              disableYouTubeCaptions(event.target);
                              try {
                                if (typeof event.target.setPlaybackQuality === 'function') {
                                  event.target.setPlaybackQuality(targetQuality);
                                }
                              } catch (e) {}
                              startTimer();
                              notifyParent({
                                type: 'yt_state',
                                state: 'playing',
                                isPlaying: true,
                                duration: player.getDuration() || 0,
                                current: player.getCurrentTime() || 0
                              });
                            } else if (event.data === YT.PlayerState.PAUSED) {
                              if (!userPaused && isBackgroundMode) {
                                var nowTs = Date.now();
                                if (nowTs - lastBgAutoResumeAt > 5000) {
                                  bgAutoResumeCount = 0;
                                }
                                if (bgAutoResumeCount < 4) {
                                  bgAutoResumeCount++;
                                  lastBgAutoResumeAt = nowTs;
                                  setTimeout(function() {
                                    if (!userPaused && isBackgroundMode && player && typeof player.playVideo === 'function') {
                                      try { player.playVideo(); } catch (e) {}
                                    }
                                  }, 80);
                                  return;
                                }
                              }
                              stopTimer();
                              notifyParent({
                                type: 'yt_state',
                                state: 'paused',
                                isPlaying: false,
                                duration: player.getDuration() || 0,
                                current: player.getCurrentTime() || 0
                              });
                            } else if (event.data === YT.PlayerState.ENDED) {
                              stopTimer();
                              notifyParent({ type: 'yt_ended' });
                            } else if (event.data === YT.PlayerState.BUFFERING) {
                              if (userPaused) {
                                stopTimer();
                                try { event.target.pauseVideo(); } catch (e) {}
                                return;
                              }
                              disableYouTubeCaptions(event.target);
                              notifyParent({
                                type: 'yt_state',
                                state: 'buffering',
                                isPlaying: !userPaused
                              });
                            }
                          },
                          onError: function(event) {
                            stopTimer();
                            notifyParent({ type: 'yt_error', code: event.data });
                          }
                        }
                      });
                    }

                    window.addEventListener('message', function(ev) {
                      try {
                        var msg = typeof ev.data === 'string' ? JSON.parse(ev.data) : ev.data;
                        if (!msg) return;
                        if (msg.cmd === 'set_bg') {
                          var nextBg = Boolean(msg.value);
                          if (isBackgroundMode !== nextBg) {
                            isBackgroundMode = nextBg;
                            if (!userPaused && progressTimer) {
                              startTimer();
                            }
                          }
                          if (isBackgroundMode && !userPaused && player && typeof player.playVideo === 'function') {
                            try { player.playVideo(); } catch (e) {}
                          }
                          return;
                        }
                        if (msg.cmd === 'pause') {
                          userPaused = true;
                          stopTimer();
                          if (player && typeof player.pauseVideo === 'function') {
                            try { player.pauseVideo(); } catch (e) {}
                          }
                          notifyParent({
                            type: 'yt_state',
                            state: 'paused',
                            isPlaying: false
                          });
                          return;
                        }
                        if (msg.cmd === 'stop') {
                          userPaused = true;
                          stopTimer();
                          if (player && typeof player.stopVideo === 'function') {
                            try { player.stopVideo(); } catch (e) {}
                          }
                          return;
                        }
                        if (msg.cmd === 'play') {
                          userPaused = false;
                          bgAutoResumeCount = 0;
                          if (!player || typeof player.playVideo !== 'function') return;
                          player.playVideo();
                          startTimer();
                          notifyParent({
                            type: 'yt_state',
                            state: 'playing',
                            isPlaying: true,
                            duration: (typeof player.getDuration === 'function' ? player.getDuration() : 0) || 0,
                            current: (typeof player.getCurrentTime === 'function' ? player.getCurrentTime() : 0) || 0
                          });
                          return;
                        }
                        if (!player) return;
                        if (msg.cmd === 'seek' && typeof player.seekTo === 'function') {
                          var targetSec = (typeof msg.seconds === 'number') ? msg.seconds : (parseFloat(msg.value) || 0);
                          if (targetSec < 0) targetSec = 0;
                          player.seekTo(targetSec, true);
                          notifyParent({
                            type: 'yt_progress',
                            current: targetSec,
                            duration: (typeof player.getDuration === 'function' ? player.getDuration() : 0) || 0
                          });
                        } else if (msg.cmd === 'volume' && typeof player.setVolume === 'function') {
                          player.setVolume(Math.round((parseFloat(msg.value) || 1) * 100));
                        } else if (msg.cmd === 'mute' && typeof player.mute === 'function') {
                          player.mute();
                          notifyParent({ type: 'yt_mute', muted: true });
                        } else if (msg.cmd === 'unmute' && typeof player.unMute === 'function') {
                          player.unMute();
                          notifyParent({ type: 'yt_mute', muted: false });
                        } else if (msg.cmd === 'speed' && typeof player.setPlaybackRate === 'function') {
                          player.setPlaybackRate(parseFloat(msg.value) || 1.0);
                        } else if (msg.cmd === 'quality' && typeof player.setPlaybackQuality === 'function') {
                          player.setPlaybackQuality(msg.value || 'tiny');
                        } else if (msg.cmd === 'load' && msg.videoId && typeof player.loadVideoById === 'function') {
                          userPaused = false;
                          bgAutoResumeCount = 0;
                          player.loadVideoById(msg.videoId);
                          startTimer();
                        }
                      } catch (e) {}
                    });
                  </script>
                </body>
                </html>
              """.trimIndent()
              val headers = mapOf(
                  "Access-Control-Allow-Origin" to "*",
                  "Cache-Control" to "no-cache"
              )
              return WebResourceResponse(
                  "text/html",
                  "UTF-8",
                  200,
                  "OK",
                  headers,
                  java.io.ByteArrayInputStream(embedHtml.toByteArray(Charsets.UTF_8)))
            }

            if (url.startsWith("https://soundwave.local/cover") || url.startsWith("http://soundwave.local/cover")) {
              try {
                val uriStr = request.url.getQueryParameter("uri")
                if (!uriStr.isNullOrEmpty()) {
                  val decodedStr = if (uriStr.startsWith("content://") || uriStr.startsWith("file://")) uriStr else Uri.decode(uriStr)
                  val imageUri = Uri.parse(decodedStr)
                  val mimeType = contentResolver.getType(imageUri) ?: "image/jpeg"
                  val headers = mapOf(
                      "Access-Control-Allow-Origin" to "*",
                      "Cache-Control" to "max-age=86400"
                  )
                  try {
                    val inputStream = contentResolver.openInputStream(imageUri)
                    if (inputStream != null) {
                      return WebResourceResponse(mimeType, null, 200, "OK", headers, inputStream)
                    }
                  } catch (_: Exception) {}

                  // Fallback: se for URI SAF de armazenamento primário, tenta abrir o arquivo direto
                  val fullDecoded = Uri.decode(decodedStr)
                  if (fullDecoded.contains("primary:")) {
                    val relPath = fullDecoded.substringAfterLast("primary:")
                    val directFile = File("/storage/emulated/0/$relPath")
                    if (directFile.exists() && directFile.canRead()) {
                      return WebResourceResponse(mimeType, null, 200, "OK", headers, java.io.FileInputStream(directFile))
                    }
                  }
                }
              } catch (e: Exception) {
                Log.w("SoundWaveCover", "Error serving folder cover image: ${e.message}")
              }
              return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null)
            }

            if (url.startsWith("https://soundwave.local/audio_cover") || url.startsWith("http://soundwave.local/audio_cover")) {
              try {
                val uriStr = request.url.getQueryParameter("uri")
                if (!uriStr.isNullOrEmpty()) {
                  val decodedStr = if (uriStr.startsWith("content://") || uriStr.startsWith("file://")) uriStr else Uri.decode(uriStr)
                  val audioUri = Uri.parse(decodedStr)
                  val headers = mapOf(
                      "Access-Control-Allow-Origin" to "*",
                      "Cache-Control" to "max-age=86400"
                  )

                  // Resolve physical file path early so we know if it lives in a generic download folder
                  var filePath: String? = null
                  if (audioUri.scheme == "file") {
                    filePath = audioUri.path
                  }
                  if (filePath == null) {
                    try {
                      contentResolver.query(audioUri, arrayOf("_data"), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                          val dIdx = c.getColumnIndex("_data")
                          if (dIdx != -1) filePath = c.getString(dIdx)
                        }
                      }
                    } catch (_: Exception) {}
                  }
                  if (filePath == null) {
                    val fullDecoded = Uri.decode(decodedStr)
                    if (fullDecoded.contains("primary:")) {
                      val rel = fullDecoded.substringAfterLast("primary:")
                      filePath = "/storage/emulated/0/$rel"
                    }
                  }

                  // 1. ALWAYS extract embedded artwork directly from THIS exact audio file first
                  // (Prevents Android MediaStore's folder-bucket ALBUM_ID from mixing covers across songs in Download/SoundWave)
                  val retriever = android.media.MediaMetadataRetriever()
                  try {
                    var sourceSet = false
                    if (!filePath.isNullOrEmpty() && File(filePath!!).exists()) {
                      try {
                        retriever.setDataSource(filePath)
                        sourceSet = true
                      } catch (_: Exception) {}
                    }
                    if (!sourceSet) {
                      retriever.setDataSource(applicationContext, audioUri)
                    }
                    val embeddedBytes = retriever.embeddedPicture
                    if (embeddedBytes != null && embeddedBytes.isNotEmpty()) {
                      return WebResourceResponse("image/jpeg", null, 200, "OK", headers, java.io.ByteArrayInputStream(embeddedBytes))
                    }
                  } catch (_: Exception) {
                  } finally {
                    try { retriever.release() } catch (_: Exception) {}
                  }

                  val audioFile = if (!filePath.isNullOrEmpty()) File(filePath!!) else null
                  val parentDir = audioFile?.parentFile
                  val isGenericParent = isGenericCollectionFolder(parentDir?.name) || isGenericCollectionFolder(filePath?.substringBeforeLast("/"))

                  // 2. Track-specific matching image in the same folder (e.g. "Zeca Pagodinho - Quem e Ela.jpg")
                  if (parentDir != null && parentDir.exists() && parentDir.isDirectory && audioFile != null) {
                    val baseName = audioFile.nameWithoutExtension
                    val imageFiles = parentDir.listFiles { _, name ->
                      name.matches(Regex(".*\\.(jpg|jpeg|png|webp|bmp|gif|jfif)$", RegexOption.IGNORE_CASE))
                    }
                    if (!imageFiles.isNullOrEmpty()) {
                      val exactTrackImg = imageFiles.find { f -> f.nameWithoutExtension.equals(baseName, ignoreCase = true) }
                      if (exactTrackImg != null && exactTrackImg.exists() && exactTrackImg.canRead()) {
                        val mime = if (exactTrackImg.name.endsWith(".png", true)) "image/png" else "image/jpeg"
                        return WebResourceResponse(mime, null, 200, "OK", headers, java.io.FileInputStream(exactTrackImg))
                      }

                      // Only fall back to folder cover (cover.jpg / folder.jpg) if parentDir is a dedicated album folder, NOT Download/SoundWave
                      if (!isGenericParent) {
                        val bestImage = imageFiles.find { f ->
                          val n = f.name.lowercase()
                          n.contains("cover") || n.contains("folder") || n.contains("album") ||
                              n.contains("front") || n.contains("capa") || n.contains("art") || n.contains("thumb")
                        } ?: imageFiles.first()

                        if (bestImage.exists() && bestImage.canRead()) {
                          val mime = if (bestImage.name.endsWith(".png", true)) "image/png" else "image/jpeg"
                          return WebResourceResponse(mime, null, 200, "OK", headers, java.io.FileInputStream(bestImage))
                        }
                      }
                    }
                  }

                  // 3. Only use MediaStore ALBUM_ID / loadThumbnail when NOT in a generic download folder and album metadata isn't generic
                  if (!isGenericParent) {
                    var mediaAlbumName = ""
                    var mediaAlbumId = -1L
                    try {
                      contentResolver.query(
                          audioUri,
                          arrayOf(android.provider.MediaStore.Audio.Media.ALBUM_ID, android.provider.MediaStore.Audio.Media.ALBUM),
                          null,
                          null,
                          null
                      )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                          val albumIdCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.ALBUM_ID)
                          val albumCol = cursor.getColumnIndex(android.provider.MediaStore.Audio.Media.ALBUM)
                          if (albumIdCol != -1) mediaAlbumId = cursor.getLong(albumIdCol)
                          if (albumCol != -1) mediaAlbumName = cursor.getString(albumCol) ?: ""
                        }
                      }
                    } catch (_: Exception) {}

                    if (!isGenericCollectionFolder(mediaAlbumName)) {
                      if (mediaAlbumId > 0) {
                        try {
                          val artUri = android.content.ContentUris.withAppendedId(
                              android.net.Uri.parse("content://media/external/audio/albumart"), mediaAlbumId)
                          val stream = contentResolver.openInputStream(artUri)
                          if (stream != null) {
                            return WebResourceResponse("image/jpeg", null, 200, "OK", headers, stream)
                          }
                        } catch (_: Exception) {}
                      }

                      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        try {
                          val bitmap = contentResolver.loadThumbnail(audioUri, android.util.Size(400, 400), null)
                          val baos = java.io.ByteArrayOutputStream()
                          bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                          return WebResourceResponse("image/jpeg", null, 200, "OK", headers, java.io.ByteArrayInputStream(baos.toByteArray()))
                        } catch (_: Exception) {}
                      }
                    }
                  }
                }
              } catch (e: Exception) {
                Log.w("SoundWaveAudioCover", "Error serving audio cover: ${e.message}")
              }
              return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null)
            }

            if (url.startsWith("https://soundwave.local/lan_proxy") || url.startsWith("http://soundwave.local/lan_proxy")) {
              val corsHeaders = mapOf(
                  "Access-Control-Allow-Origin" to "*",
                  "Access-Control-Allow-Methods" to "GET, OPTIONS",
                  "Access-Control-Allow-Headers" to "*",
                  "Cache-Control" to "no-store"
              )
              if (request.method.equals("OPTIONS", ignoreCase = true)) {
                return WebResourceResponse("text/plain", "UTF-8", 204, "No Content", corsHeaders, null)
              }
              val targetUrl = request.url.getQueryParameter("url") ?: ""
              if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                val errBody = JSONObject().apply {
                  put("ok", false)
                  put("errorType", "INVALID_URL")
                  put("message", "URL de proxy inválida")
                }.toString()
                return WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    400,
                    "Bad Request",
                    corsHeaders,
                    java.io.ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
                )
              }

              try {
                val acceptHeader = if (targetUrl.contains("/fast-download", ignoreCase = true)) {
                  "audio/mpeg, audio/*;q=0.9, */*;q=0.8"
                } else {
                  "*/*"
                }
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/2.0")
                    .header("Accept", acceptHeader)
                val apiKey = request.url.getQueryParameter("apiKey")
                if (!apiKey.isNullOrEmpty()) {
                  reqBuilder.header("X-API-Key", apiKey)
                }
                val okResp = lanFetchHttpClient.newCall(reqBuilder.build()).execute()
                if (!okResp.isSuccessful) {
                  val code = okResp.code
                  val msg = okResp.message.ifEmpty { "HTTP $code" }
                  okResp.close()
                  val errBody = JSONObject().apply {
                    put("ok", false)
                    put("errorType", "HTTP_ERROR")
                    put("status", code)
                    put("message", "Servidor retornou HTTP $code ($msg)")
                  }.toString()
                  return WebResourceResponse(
                      "application/json",
                      "UTF-8",
                      code,
                      msg,
                      corsHeaders,
                      java.io.ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
                  )
                }

                val body = okResp.body
                if (body == null) {
                  okResp.close()
                  return WebResourceResponse("application/json", "UTF-8", 502, "Empty Body", corsHeaders, null)
                }

                val rawCt = okResp.header("Content-Type")?.substringBefore(";")?.trim()
                val lowerTarget = targetUrl.lowercase()
                val mimeType = when {
                  !rawCt.isNullOrEmpty() && !rawCt.equals("application/octet-stream", ignoreCase = true) -> rawCt
                  lowerTarget.contains(".flac") -> "audio/flac"
                  lowerTarget.contains(".m4a") -> "audio/mp4"
                  lowerTarget.contains(".ogg") -> "audio/ogg"
                  lowerTarget.contains(".wav") -> "audio/wav"
                  lowerTarget.contains(".mp3") -> "audio/mpeg"
                  else -> "application/octet-stream"
                }

                val hopByHop = setOf("transfer-encoding", "connection", "keep-alive", "proxy-connection", "te", "trailers", "upgrade", "content-encoding")
                val respHeaders = mutableMapOf<String, String>()
                for (i in 0 until okResp.headers.size) {
                  val name = okResp.headers.name(i)
                  if (!hopByHop.contains(name.lowercase())) {
                    respHeaders[name] = okResp.headers.value(i)
                  }
                }
                respHeaders["Access-Control-Allow-Origin"] = "*"
                respHeaders["Access-Control-Allow-Headers"] = "*"
                respHeaders["Cache-Control"] = "no-store"

                return WebResourceResponse(
                    mimeType,
                    null,
                    okResp.code,
                    okResp.message.ifEmpty { "OK" },
                    respHeaders,
                    body.byteStream()
                )
              } catch (e: java.net.SocketTimeoutException) {
                val errBody = JSONObject().apply {
                  put("ok", false)
                  put("errorType", "TIMEOUT")
                  put("message", "Tempo esgotado ao conectar no servidor (${e.message ?: "timeout"})")
                }.toString()
                return WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    504,
                    "Gateway Timeout",
                    corsHeaders,
                    java.io.ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
                )
              } catch (e: Exception) {
                val errType = if (e is java.net.ConnectException || e is java.net.NoRouteToHostException || e is java.net.UnknownHostException) {
                  "CONNECTION_REFUSED"
                } else {
                  "NETWORK_ERROR"
                }
                val errBody = JSONObject().apply {
                  put("ok", false)
                  put("errorType", errType)
                  put("message", e.message ?: e.javaClass.simpleName)
                }.toString()
                return WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    502,
                    "Bad Gateway",
                    corsHeaders,
                    java.io.ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
                )
              }
            }

            if (!isLanOrLocalUrl(url) &&
                (url.endsWith(".mp3") ||
                    url.endsWith(".m4a") ||
                    url.endsWith(".wav") ||
                    url.endsWith(".flac") ||
                    url.contains("archive.org/download") ||
                    url.contains("incompetech.com/music") ||
                    url.startsWith("https://audio-ssl.itunes.apple.com/") ||
                    url.contains("AudioPreview"))) {
              val mimeType = if (url.endsWith(".mp3") || url.contains("archive.org") || url.contains("incompetech")) "audio/mpeg" else "audio/mp4"
              val hash = Math.abs(url.hashCode())
              val ext = if (url.contains(".m4a", true)) ".m4a" else ".mp3"
              val cacheFile = File(cacheDir, "audio_full_$hash$ext")

              try {
                val okReq =
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SoundWave/1.0")
                        .build()
                val okResp = okHttpClient.newCall(okReq).execute()
                val body = okResp.body
                if (body != null) {
                  val hopByHop = setOf("transfer-encoding", "connection", "keep-alive", "proxy-connection", "te", "trailers", "upgrade", "content-encoding")
                  val headers = mutableMapOf<String, String>()
                  for (i in 0 until okResp.headers.size) {
                    val hName = okResp.headers.name(i)
                    if (!hopByHop.contains(hName.lowercase())) {
                      headers[hName] = okResp.headers.value(i)
                    }
                  }
                  headers["Content-Type"] = mimeType
                  headers["Access-Control-Allow-Origin"] = "*"
                  headers["Accept-Ranges"] = "bytes"
                  if (isAudioCachePrefEnabled() && !cacheFile.exists() && okResp.isSuccessful) {
                    cacheStreamAudioInBackground(url, cacheFile)
                  }
                  return WebResourceResponse(
                      mimeType,
                      null,
                      okResp.code,
                      "OK",
                      headers,
                      body.byteStream())
                }
              } catch (e: Exception) {
                Log.w("SoundWave", "Intercept audio error, checking cache: ${e.message}")
                if (cacheFile.exists() && cacheFile.length() > 30000) {
                  cacheFile.setLastModified(System.currentTimeMillis())
                  val headers = mutableMapOf(
                      "Content-Type" to mimeType,
                      "Access-Control-Allow-Origin" to "*",
                      "Accept-Ranges" to "bytes"
                  )
                  return WebResourceResponse(
                      mimeType,
                      null,
                      200,
                      "OK",
                      headers,
                      java.io.FileInputStream(cacheFile))
                }
              }
            }
            return super.shouldInterceptRequest(view, request)
          }

          // CRITICAL: Handle renderer crash with backoff + safe-mode downgrade to prevent restart loops
          override fun onRenderProcessGone(
              view: WebView?,
              detail: RenderProcessGoneDetail?
          ): Boolean {
            val didCrash = detail?.didCrash() ?: false
            val nowMs = System.currentTimeMillis()
            renderCrashTimestamps.removeAll { nowMs - it > 90_000L }
            renderCrashTimestamps.add(nowMs)
            val recentCrashes = renderCrashTimestamps.size
            if (recentCrashes >= 2) {
              lowPowerSafeModeActive = true
            }
            Log.e(
                "SoundWave",
                "WebView renderer process gone (didCrash=$didCrash, recentCrashes=$recentCrashes, safeMode=$lowPowerSafeModeActive)")

            if (isFinishing || isDestroyed) return true

            // Destroy the dead view safely
            view?.let {
              try {
                container.removeView(it)
                it.destroy()
              } catch (_: Exception) {}
            }
            webView = null
            pendingWebViewRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }

            if (recentCrashes >= 4) {
              // Break endless crash-restart loop on memory/GPU constrained tablets
              try {
                AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Modo de Proteção SoundWave")
                    .setMessage("O sistema gráfico do aparelho reiniciou a tela por excesso de uso de GPU/memória. Deseja reabrir em Modo Leve (sem efeitos pesados)?")
                    .setCancelable(false)
                    .setPositiveButton("Modo Leve") { _, _ ->
                      lowPowerSafeModeActive = true
                      renderCrashTimestamps.clear()
                      getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
                          .edit()
                          .putString("tv_mode_pref", "mobile")
                          .apply()
                      tvModeActive = resolveEffectiveTvMode()
                      setupWebView()
                    }
                    .setNegativeButton("Recarregar") { _, _ ->
                      lowPowerSafeModeActive = true
                      renderCrashTimestamps.clear()
                      setupWebView()
                    }
                    .show()
              } catch (_: Exception) {
                finish()
              }
              return true
            }

            val delayMs = when (recentCrashes) {
              1 -> 350L
              2 -> 1400L
              else -> 2800L
            }
            val recoveryRunnable = Runnable {
              if (!isFinishing && !isDestroyed) {
                setupWebView()
              }
            }
            pendingWebViewRecoveryRunnable = recoveryRunnable
            mainHandler.postDelayed(recoveryRunnable, delayMs)
            return true
          }
        }

    // Handle audio downloads directly through DownloadManager
    newWebView.setDownloadListener { url, userAgent, _, mimetype, _ ->
      try {
        val fileName = url.substringAfterLast("/", "audio_download.mp3")
        val soundWaveSubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SoundWave")
        if (!soundWaveSubDir.exists()) {
          soundWaveSubDir.mkdirs()
        }

        val request =
            DownloadManager.Request(Uri.parse(url)).apply {
              setMimeType(mimetype)
              addRequestHeader("User-Agent", userAgent)
              setDescription("Baixando via SoundWave")
              setTitle(fileName)
              setNotificationVisibility(
                  DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
              setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "SoundWave/$fileName")
            }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val downloadId = manager.enqueue(request)
        Toast.makeText(this, "⬇️ Download iniciado em Download/SoundWave: $fileName", Toast.LENGTH_SHORT).show()

        // Notify SoundWave PWA to add to library automatically
        newWebView.post {
          val quotedName = JSONObject.quote(fileName)
          val quotedUrl = JSONObject.quote(url)
          newWebView.evaluateJavascript(
              "if (window.onNativeDownloadRegistered) { window.onNativeDownloadRegistered($quotedName, $quotedUrl); }",
              null)
        }
        monitorDownloadProgress(downloadId, fileName, manager)
      } catch (e: Exception) {
        try {
          val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
          startActivity(intent)
        } catch (_: Exception) {
          Toast.makeText(this, "Erro ao iniciar download", Toast.LENGTH_SHORT).show()
        }
      }
    }

    newWebView.loadUrl("file:///android_asset/soundwave/index.html")
  }

  private fun handleMagnetUrl(magnetUri: String) {
    try {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(magnetUri))
      startActivity(intent)
      Toast.makeText(this, "Abrindo no cliente Torrent...", Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
      val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      val clip = ClipData.newPlainText("Magnet Link", magnetUri)
      clipboard.setPrimaryClip(clip)
      Toast.makeText(
              this,
              "Nenhum cliente Torrent encontrado. Link Magnet copiado com sucesso!",
              Toast.LENGTH_LONG)
          .show()
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    val action = intent.action
    if (!action.isNullOrEmpty()) {
      handleMediaAction(action)
    }
  }

  fun seekFromMediaSession(seconds: Float) {
    runOnUiThread {
      try {
        torrentBridge.seekAudioNative(seconds)
      } catch (e: Exception) {
        Log.w("SoundWave", "Direct seek error: ${e.message}")
      }
      webView?.evaluateJavascript(
          "if (typeof activeAudioMode !== 'undefined' && activeAudioMode === 'youtube' && typeof sendYouTubePlayerCommand === 'function') { sendYouTubePlayerCommand({ cmd: 'seek', seconds: $seconds }); } else if (typeof activeAudioMode !== 'undefined' && activeAudioMode === 'native' && window.AndroidTorrentBridge && typeof window.AndroidTorrentBridge.seekAudioNative === 'function') { window.AndroidTorrentBridge.seekAudioNative($seconds); } else if (typeof audio !== 'undefined') { audio.currentTime = $seconds; }",
          null
      )
    }
  }

  fun stopPlaybackFromAppClose() {
    mediaServiceStoppedByUser = true
    isAudioPlaying = false
    torrentBridge.stopAudioNative()
    abandonAudioFocus()
    runOnUiThread {
      try {
        webView?.evaluateJavascript(
            "if (typeof window.stopPlaybackFromNative === 'function') { window.stopPlaybackFromNative(); } else if (typeof stopAllAudioEngines === 'function') { stopAllAudioEngines(); }",
            null
        )
      } catch (_: Exception) {}
      MusicPlaybackService.stop(this)
      FloatingBubbleService.hide(this)
    }
  }

  fun handleMediaAction(action: String) {
    runOnUiThread {
      when (action) {
        MediaControlReceiver.ACTION_PLAY_PAUSE, "ACTION_PLAY_PAUSE", Intent.ACTION_MEDIA_BUTTON -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof togglePlay === 'function') togglePlay();", null)
        }
        MediaControlReceiver.ACTION_PLAY, "ACTION_PLAY" -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript(
              "if (typeof window.playPlaybackExplicit === 'function') { window.playPlaybackExplicit(); } else if (typeof togglePlay === 'function' && typeof AppState !== 'undefined' && !AppState.isPlaying) { togglePlay(); }",
              null
          )
        }
        MediaControlReceiver.ACTION_PAUSE, "ACTION_PAUSE" -> {
          isAudioPlaying = false
          torrentBridge.pauseAudioNative()
          webView?.evaluateJavascript(
              "if (typeof window.pausePlaybackExplicit === 'function') { window.pausePlaybackExplicit(); } else if (typeof togglePlay === 'function' && typeof AppState !== 'undefined' && AppState.isPlaying) { togglePlay(); }",
              null
          )
        }
        MediaControlReceiver.ACTION_NEXT, "ACTION_NEXT" -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof playNext === 'function') playNext();", null)
        }
        MediaControlReceiver.ACTION_PREV, "ACTION_PREV" -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof playPrev === 'function') playPrev();", null)
        }
        MediaControlReceiver.ACTION_STOP, "ACTION_STOP" -> {
          stopPlaybackFromAppClose()
        }
      }
    }
  }

  private fun notifyWebViewBackgroundState(inBackground: Boolean) {
    try {
      if (!inBackground || webAudioKeepAliveRequired) {
        webView?.onResume()
        webView?.resumeTimers()
      }
      webView?.evaluateJavascript(
          "if (typeof window.onAppBackgroundStateChanged === 'function') { window.onAppBackgroundStateChanged($inBackground); }",
          null
      )
      if (inBackground && !webAudioKeepAliveRequired) {
        mainHandler.postDelayed({
          try {
            if (!webAudioKeepAliveRequired && !isFinishing && !isDestroyed) {
              webView?.onPause()
              webView?.pauseTimers()
            }
          } catch (_: Exception) {}
        }, 180L)
      }
    } catch (_: Exception) {}
  }

  override fun onUserLeaveHint() {
    super.onUserLeaveHint()
    if (isFinishing) return
    notifyWebViewBackgroundState(true)
    val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
    val bubbleEnabled = prefs.getBoolean("floating_bubble_enabled", true)
    if (isAudioPlaying && !mediaServiceStoppedByUser) {
      if (isNotificationsPrefEnabled()) {
        MusicPlaybackService.startOrUpdate(
            this,
            currentTrackTitle,
            currentTrackArtist,
            true,
            currentCoverUrl.ifEmpty { null }
        )
      }
      if (!isAndroidTvDevice() && bubbleEnabled && android.provider.Settings.canDrawOverlays(this)) {
        FloatingBubbleService.show(
            this,
            currentTrackTitle,
            true,
            currentCoverUrl.ifEmpty { null }
        )
      }
    }
  }

  override fun onPause() {
    super.onPause()
    try {
      if (!isFinishing) {
        if (webAudioKeepAliveRequired) {
          webView?.resumeTimers()
        } else {
          webView?.onPause()
          webView?.pauseTimers()
        }
      }
    } catch (_: Exception) {}
  }

  override fun onStop() {
    super.onStop()
    if (isChangingConfigurations) return
    if (isFinishing) {
      stopPlaybackFromAppClose()
      return
    }
    notifyWebViewBackgroundState(true)
    val prefs = getSharedPreferences("soundwave_prefs", Context.MODE_PRIVATE)
    val bubbleEnabled = prefs.getBoolean("floating_bubble_enabled", true)
    if (isAudioPlaying && !mediaServiceStoppedByUser) {
      if (isNotificationsPrefEnabled()) {
        MusicPlaybackService.startOrUpdate(
            this,
            currentTrackTitle,
            currentTrackArtist,
            true,
            currentCoverUrl.ifEmpty { null }
        )
      }
      if (!isAndroidTvDevice() && bubbleEnabled && android.provider.Settings.canDrawOverlays(this) && !FloatingBubbleService.isBubbleShowing) {
        FloatingBubbleService.show(
            this,
            currentTrackTitle,
            true,
            currentCoverUrl.ifEmpty { null }
        )
      }
    }
  }

  override fun onResume() {
    super.onResume()
    instance = this
    try {
      webView?.onResume()
      webView?.resumeTimers()
    } catch (_: Exception) {}
    notifyWebViewBackgroundState(false)
    FloatingBubbleService.hide(this)
    webView?.evaluateJavascript(
        "if (typeof window.syncBubbleButtonUI === 'function') { window.syncBubbleButtonUI(); }",
        null
    )
    AppUpdateManager.resumePendingInstallIfAllowed(this)
  }

  override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
    val keyCode = event.keyCode
    val action = event.action

    // Global media remote keys (Mi Box remote / Bluetooth headset / media keys)
    if (action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
      when (keyCode) {
        android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof togglePlay === 'function') togglePlay();", null)
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof window.playPlaybackExplicit === 'function') { window.playPlaybackExplicit(); } else if (typeof togglePlay === 'function' && typeof AppState !== 'undefined' && !AppState.isPlaying) { togglePlay(); }", null)
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
          isAudioPlaying = false
          torrentBridge.pauseAudioNative()
          webView?.evaluateJavascript("if (typeof window.pausePlaybackExplicit === 'function') { window.pausePlaybackExplicit(); } else if (typeof togglePlay === 'function' && typeof AppState !== 'undefined' && AppState.isPlaying) { togglePlay(); }", null)
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof playNext === 'function') playNext();", null)
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
          mediaServiceStoppedByUser = false
          webView?.evaluateJavascript("if (typeof playPrev === 'function') playPrev();", null)
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_STOP -> {
          stopPlaybackFromAppClose()
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
          webView?.evaluateJavascript("if (typeof window.tvSeekRelative === 'function') window.tvSeekRelative(10);", null)
          return true
        }
        android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> {
          webView?.evaluateJavascript("if (typeof window.tvSeekRelative === 'function') window.tvSeekRelative(-10);", null)
          return true
        }
      }
    }

    // D-Pad Remote Control Spatial Navigation when TV Mode is active and not typing inside virtual keyboard
    if (tvModeActive && !tvEditingTextInput) {
      val mappedKey = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_UP -> "UP"
        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "DOWN"
        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "LEFT"
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> "RIGHT"
        android.view.KeyEvent.KEYCODE_DPAD_CENTER,
        android.view.KeyEvent.KEYCODE_ENTER,
        android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> "OK"
        android.view.KeyEvent.KEYCODE_MENU -> "MENU"
        android.view.KeyEvent.KEYCODE_INFO -> "INFO"
        android.view.KeyEvent.KEYCODE_CHANNEL_UP -> "CH_UP"
        android.view.KeyEvent.KEYCODE_CHANNEL_DOWN -> "CH_DOWN"
        else -> null
      }
      if (mappedKey != null) {
        if (action == android.view.KeyEvent.ACTION_DOWN) {
          val allowRepeat = mappedKey == "UP" || mappedKey == "DOWN" || mappedKey == "LEFT" || mappedKey == "RIGHT"
          if (event.repeatCount == 0 || (allowRepeat && event.repeatCount % 2 == 1)) {
            webView?.evaluateJavascript(
                "if (typeof window.handleTvRemoteKey === 'function') { window.handleTvRemoteKey('$mappedKey'); }",
                null
            )
          }
        }
        return true
      }
    }

    return super.dispatchKeyEvent(event)
  }

  override fun onDestroy() {
    hideCustomVideoView()
    pendingWebViewRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingWebViewRecoveryRunnable = null
    if (instance == this) instance = null
    if (!isChangingConfigurations) {
      webAudioKeepAliveRequired = false
      mediaServiceStoppedByUser = true
      isAudioPlaying = false
      torrentBridge.stopAudioNative()
      abandonAudioFocus()
      MusicPlaybackService.stop(this)
      FloatingBubbleService.hide(this)
    }
    webView?.let { wv ->
      try {
        wv.stopLoading()
        wv.loadUrl("about:blank")
        wv.onPause()
        wv.pauseTimers()
      } catch (_: Exception) {}
      container.removeView(wv)
      wv.destroy()
    }
    webView = null
    super.onDestroy()
  }
}
