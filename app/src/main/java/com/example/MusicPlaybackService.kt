package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MusicPlaybackService : Service() {

  companion object {
    const val CHANNEL_ID = "soundwave_media_playback"
    const val NOTIFICATION_ID = 1001

    const val ACTION_START_OR_UPDATE = "com.example.soundwave.START_OR_UPDATE"
    const val ACTION_STOP_SERVICE = "com.example.soundwave.STOP_SERVICE"

    const val EXTRA_TITLE = "extra_title"
    const val EXTRA_ARTIST = "extra_artist"
    const val EXTRA_IS_PLAYING = "extra_is_playing"
    const val EXTRA_COVER_URL = "extra_cover_url"
    const val EXTRA_DURATION_MS = "extra_duration_ms"
    const val EXTRA_POSITION_MS = "extra_position_ms"
    const val EXTRA_STARTED_AS_FGS = "extra_started_as_fgs"

    val failedEmbeddedArtSet = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile
    var isServiceRunning = false
      private set

    fun startOrUpdate(
        context: Context,
        title: String,
        artist: String,
        isPlaying: Boolean,
        coverUrl: String? = null,
        durationMs: Long = 0L,
        positionMs: Long = 0L
    ) {
      // Never spin up a fresh foreground service solely to report a paused state
      if (!isPlaying && !isServiceRunning) {
        return
      }
      val shouldStartAsFgs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isServiceRunning && isPlaying
      val intent = Intent(context, MusicPlaybackService::class.java).apply {
        action = ACTION_START_OR_UPDATE
        putExtra(EXTRA_TITLE, title)
        putExtra(EXTRA_ARTIST, artist)
        putExtra(EXTRA_IS_PLAYING, isPlaying)
        putExtra(EXTRA_COVER_URL, coverUrl)
        putExtra(EXTRA_DURATION_MS, durationMs)
        putExtra(EXTRA_POSITION_MS, positionMs)
        putExtra(EXTRA_STARTED_AS_FGS, shouldStartAsFgs)
      }
      try {
        if (shouldStartAsFgs) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (e: Exception) {
        // Android 12+ background FGS restriction or MIUI race: try regular startService if safe
        Log.w("MusicPlaybackService", "Error starting playback service (fgs=$shouldStartAsFgs): ${e.message}")
        if (shouldStartAsFgs) {
          try {
            intent.putExtra(EXTRA_STARTED_AS_FGS, false)
            context.startService(intent)
          } catch (_: Exception) {}
        }
      }
    }

    fun stop(context: Context) {
      try {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(NOTIFICATION_ID)
      } catch (_: Exception) {}
      if (!isServiceRunning) {
        try {
          context.stopService(Intent(context, MusicPlaybackService::class.java))
        } catch (_: Exception) {}
        return
      }
      val intent = Intent(context, MusicPlaybackService::class.java).apply {
        action = ACTION_STOP_SERVICE
      }
      try {
        context.startService(intent)
      } catch (e: Exception) {
        Log.w("MusicPlaybackService", "Error stopping playback service: ${e.message}")
        try {
          context.stopService(Intent(context, MusicPlaybackService::class.java))
        } catch (_: Exception) {}
      }
    }
  }

  private var mediaSession: MediaSession? = null
  private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
  private var coverLoadJob: Job? = null
  private var currentCoverBitmap: Bitmap? = null
  private var lastCoverUrl: String? = null
  private var wakeLock: android.os.PowerManager.WakeLock? = null
  private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

  private var currentTitle = "SoundWave"
  private var currentArtist = "Tocando agora"
  private var isPlaying = true
  private var currentDurationMs = 0L
  private var currentPositionMs = 0L
  private var cachedDefaultIcon: Bitmap? = null
  private var lastNotifiedKey: String = ""
  @Volatile private var isServiceStopped = false
  @Volatile private var isForegroundActive = false
  @Volatile private var hasEnteredForegroundOnce = false
  @Volatile private var pendingForegroundAck = false

  override fun onCreate() {
    super.onCreate()
    isServiceRunning = true
    createNotificationChannel()
    setupMediaSession()
    initLocks()
  }

  private fun getDefaultIconBitmap(): Bitmap? {
    cachedDefaultIcon?.let { if (!it.isRecycled) return it }
    return try {
      val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeResource(resources, R.drawable.soundwave_icon_1793581483680, opts)
      var sample = 1
      val maxDim = 128
      while ((opts.outWidth / sample) > maxDim * 2 || (opts.outHeight / sample) > maxDim * 2) {
        sample *= 2
      }
      val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.RGB_565
      }
      BitmapFactory.decodeResource(resources, R.drawable.soundwave_icon_1793581483680, decodeOpts)?.also {
        cachedDefaultIcon = it
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun initLocks() {
    try {
      val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
      wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SoundWave::BackgroundPlaybackWakeLock")?.apply {
        setReferenceCounted(false)
      }
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
      @Suppress("DEPRECATION")
      val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
      } else {
        android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
      }
      wifiLock = wm?.createWifiLock(mode, "SoundWave::BackgroundWifiLock")?.apply {
        setReferenceCounted(false)
      }
    } catch (e: Exception) {
      Log.w("MusicPlaybackService", "Failed to init locks: ${e.message}")
    }
  }

  private fun updateLocks(playing: Boolean) {
    try {
      if (playing) {
        if (wakeLock?.isHeld == false) {
          wakeLock?.acquire(4 * 60 * 60 * 1000L) // up to 4h continuous playback
        }
        if (wifiLock?.isHeld == false) {
          wifiLock?.acquire()
        }
      } else {
        if (wakeLock?.isHeld == true) {
          wakeLock?.release()
        }
        if (wifiLock?.isHeld == true) {
          wifiLock?.release()
        }
      }
    } catch (_: Exception) {}
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
    if (startedAsFgs) {
      pendingForegroundAck = true
    }

    if (intent == null) {
      // Honor any pending startForegroundService() obligation before stopping self (prevents MIUI crash)
      if (pendingForegroundAck || !hasEnteredForegroundOnce) {
        promoteMinimalForeground()
      }
      stopPlaybackNotification()
      return START_NOT_STICKY
    }
    when (intent.action) {
      ACTION_STOP_SERVICE -> {
        isServiceStopped = true
        isPlaying = false
        coverLoadJob?.cancel()
        updateLocks(false)
        if (pendingForegroundAck) {
          promoteMinimalForeground()
        }
        stopPlaybackNotification()
        return START_NOT_STICKY
      }
      ACTION_START_OR_UPDATE -> {
        isServiceStopped = false
        currentTitle = intent.getStringExtra(EXTRA_TITLE) ?: "SoundWave"
        currentArtist = intent.getStringExtra(EXTRA_ARTIST) ?: "Música"
        isPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, true)
        val coverUrl = intent.getStringExtra(EXTRA_COVER_URL)
        currentDurationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0L)
        currentPositionMs = intent.getLongExtra(EXTRA_POSITION_MS, 0L)

        // Promote to foreground IMMEDIATELY before any lock/session/bitmap work
        if (pendingForegroundAck || (isPlaying && !isForegroundActive)) {
          showNotification(forceForeground = true)
        }

        updateLocks(isPlaying)

        if (coverUrl.isNullOrEmpty()) {
          coverLoadJob?.cancel()
          lastCoverUrl = null
          currentCoverBitmap = null
          updateMediaSessionState()
          showNotification()
        } else if (coverUrl != lastCoverUrl) {
          coverLoadJob?.cancel()
          lastCoverUrl = coverUrl
          val cached = CoverLoader.getCached(coverUrl)
          if (cached != null) {
            currentCoverBitmap = cached
            updateMediaSessionState()
            showNotification()
          } else {
            currentCoverBitmap = null
            updateMediaSessionState()
            showNotification()

            val targetUrl = coverUrl
            coverLoadJob = serviceScope.launch {
              val bmp = CoverLoader.loadBitmap(this@MusicPlaybackService, targetUrl)
              withContext(Dispatchers.Main) {
                if (!isServiceStopped && isServiceRunning && lastCoverUrl == targetUrl && bmp != null) {
                  currentCoverBitmap = bmp
                  lastNotifiedKey = ""
                  updateMediaSessionState()
                  showNotification()
                }
              }
            }
          }
        } else {
          updateMediaSessionState()
          showNotification()
        }
      }
      else -> {
        if (pendingForegroundAck) {
          promoteMinimalForeground()
        }
        if (!isServiceStopped) {
          showNotification()
        }
      }
    }
    return START_NOT_STICKY
  }

  private fun promoteMinimalForeground() {
    try {
      val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Notification.Builder(this, CHANNEL_ID)
      } else {
        @Suppress("DEPRECATION")
        Notification.Builder(this)
      }
      val notif = builder
          .setSmallIcon(R.drawable.ic_notif_music)
          .setContentTitle(currentTitle)
          .setContentText(currentArtist)
          .setOngoing(false)
          .build()
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
            NOTIFICATION_ID,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
      } else {
        startForeground(NOTIFICATION_ID, notif)
      }
      hasEnteredForegroundOnce = true
      isForegroundActive = true
      pendingForegroundAck = false
    } catch (e: Exception) {
      Log.w("MusicPlaybackService", "promoteMinimalForeground error: ${e.message}")
    }
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    isServiceStopped = true
    isPlaying = false
    coverLoadJob?.cancel()
    updateLocks(false)
    try {
      MainActivity.instance?.stopPlaybackFromAppClose()
    } catch (_: Exception) {}
    try {
      FloatingBubbleService.hide(this)
    } catch (_: Exception) {}
    stopPlaybackNotification()
    super.onTaskRemoved(rootIntent)
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel =
          NotificationChannel(
              CHANNEL_ID,
              "Reprodução de Música",
              NotificationManager.IMPORTANCE_LOW
          ).apply {
            description = "Controles de reprodução do SoundWave na barra superior"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
          }
      val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      manager.createNotificationChannel(channel)
    }
  }

  private fun setupMediaSession() {
    mediaSession = MediaSession(this, "SoundWaveMediaSession").apply {
      setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
      setCallback(object : MediaSession.Callback() {
        override fun onPlay() {
          MainActivity.instance?.handleMediaAction("ACTION_PLAY")
        }
        override fun onPause() {
          MainActivity.instance?.handleMediaAction("ACTION_PAUSE")
        }
        override fun onSkipToNext() {
          MainActivity.instance?.handleMediaAction("ACTION_NEXT")
        }
        override fun onSkipToPrevious() {
          MainActivity.instance?.handleMediaAction("ACTION_PREV")
        }
        override fun onStop() {
          MainActivity.instance?.handleMediaAction("ACTION_STOP")
          stopPlaybackNotification()
        }
        override fun onSeekTo(pos: Long) {
          currentPositionMs = pos
          updateMediaSessionState()
          val seconds = pos / 1000.0f
          MainActivity.instance?.seekFromMediaSession(seconds)
        }
      })
      isActive = true
    }
  }

  private fun updateMediaSessionState() {
    if (isServiceStopped) return
    mediaSession?.isActive = true
    val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
    val speed = if (isPlaying) 1.0f else 0.0f
    val playbackState =
        PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SEEK_TO
            )
            .setState(state, currentPositionMs, speed, android.os.SystemClock.elapsedRealtime())
            .build()
    mediaSession?.setPlaybackState(playbackState)

    val metadataBuilder =
        MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "SoundWave")

    if (currentDurationMs > 0) {
      metadataBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs)
    }

    if (currentCoverBitmap != null) {
      metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentCoverBitmap)
      metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, currentCoverBitmap)
      metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, currentCoverBitmap)
    }

    mediaSession?.setMetadata(metadataBuilder.build())
  }

  private fun showNotification(forceForeground: Boolean = false) {
    if (isServiceStopped) return
    val coverKey = if (currentCoverBitmap != null) lastCoverUrl ?: "bmp" else "default"
    val notifyKey = "$currentTitle|$currentArtist|$isPlaying|$coverKey"
    if (!forceForeground && !pendingForegroundAck && notifyKey == lastNotifiedKey && hasEnteredForegroundOnce) {
      return
    }
    val openAppIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val contentPendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    val prevIntent = Intent(this, MediaControlReceiver::class.java).apply {
      action = MediaControlReceiver.ACTION_PREV
    }
    val prevPendingIntent =
        PendingIntent.getBroadcast(
            this,
            1,
            prevIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    val playPauseIntent = Intent(this, MediaControlReceiver::class.java).apply {
      action = MediaControlReceiver.ACTION_PLAY_PAUSE
    }
    val playPausePendingIntent =
        PendingIntent.getBroadcast(
            this,
            2,
            playPauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    val nextIntent = Intent(this, MediaControlReceiver::class.java).apply {
      action = MediaControlReceiver.ACTION_NEXT
    }
    val nextPendingIntent =
        PendingIntent.getBroadcast(
            this,
            3,
            nextIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    val stopIntent = Intent(this, MediaControlReceiver::class.java).apply {
      action = MediaControlReceiver.ACTION_STOP
    }
    val stopPendingIntent =
        PendingIntent.getBroadcast(
            this,
            4,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    val playPauseIcon = if (isPlaying) R.drawable.ic_notif_pause else R.drawable.ic_notif_play
    val playPauseTitle = if (isPlaying) "Pausar" else "Reproduzir"

    val prevAction =
        Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_prev),
            "Anterior",
            prevPendingIntent
        ).build()

    val playPauseAction =
        Notification.Action.Builder(
            Icon.createWithResource(this, playPauseIcon),
            playPauseTitle,
            playPausePendingIntent
        ).build()

    val nextAction =
        Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_next),
            "Próxima",
            nextPendingIntent
        ).build()

    val closeAction =
        Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_close),
            "Fechar",
            stopPendingIntent
        ).build()

    val builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          Notification.Builder(this, CHANNEL_ID)
        } else {
          @Suppress("DEPRECATION")
          Notification.Builder(this)
        }

    val mediaStyle = Notification.MediaStyle()
        .setMediaSession(mediaSession?.sessionToken)
    if (isPlaying) {
      mediaStyle.setShowActionsInCompactView(0, 1, 2)
    } else {
      mediaStyle.setShowActionsInCompactView(0, 1, 3)
    }

    builder.setSmallIcon(R.drawable.ic_notif_music)
        .setContentTitle(currentTitle)
        .setContentText(currentArtist)
        .setSubText("SoundWave")
        .setContentIntent(contentPendingIntent)
        .setDeleteIntent(stopPendingIntent)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setOngoing(isPlaying)
        .setAutoCancel(false)
        .addAction(prevAction)
        .addAction(playPauseAction)
        .addAction(nextAction)
        .addAction(closeAction)
        .setStyle(mediaStyle)

    if (currentCoverBitmap != null) {
      builder.setLargeIcon(currentCoverBitmap)
    } else {
      getDefaultIconBitmap()?.let { builder.setLargeIcon(it) }
    }

    val notification = builder.build()
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    try {
      val mustCallStartForeground = forceForeground || pendingForegroundAck || isPlaying || !hasEnteredForegroundOnce
      if (mustCallStartForeground) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          startForeground(
              NOTIFICATION_ID,
              notification,
              ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
          )
        } else {
          startForeground(NOTIFICATION_ID, notification)
        }
        hasEnteredForegroundOnce = true
        isForegroundActive = true
        pendingForegroundAck = false
      }

      if (!isPlaying) {
        // Detach from foreground while paused so the user can swipe-dismiss the notification freely
        if (isForegroundActive) {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_DETACH)
          } else {
            @Suppress("DEPRECATION")
            stopForeground(false)
          }
          isForegroundActive = false
        }
      }
      manager.notify(NOTIFICATION_ID, notification)
      lastNotifiedKey = notifyKey
    } catch (e: Exception) {
      Log.w("MusicPlaybackService", "Error updating playback notification: ${e.message}")
      // Fallback: try non-typed startForeground if Android 14+/MIUI rejected type
      if (forceForeground || pendingForegroundAck) {
        try {
          startForeground(NOTIFICATION_ID, notification)
          hasEnteredForegroundOnce = true
          isForegroundActive = true
          pendingForegroundAck = false
        } catch (_: Exception) {}
      }
    }
  }

  private fun stopPlaybackNotification() {
    isServiceStopped = true
    isServiceRunning = false
    isForegroundActive = false
    hasEnteredForegroundOnce = false
    pendingForegroundAck = false
    lastNotifiedKey = ""
    coverLoadJob?.cancel()
    updateLocks(false)
    try {
      val stoppedState = PlaybackState.Builder()
          .setState(PlaybackState.STATE_STOPPED, 0L, 0f, android.os.SystemClock.elapsedRealtime())
          .build()
      mediaSession?.setPlaybackState(stoppedState)
      mediaSession?.isActive = false
    } catch (_: Exception) {}
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        stopForeground(STOP_FOREGROUND_REMOVE)
      } else {
        @Suppress("DEPRECATION")
        stopForeground(true)
      }
    } catch (_: Exception) {}
    try {
      val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      manager.cancel(NOTIFICATION_ID)
    } catch (_: Exception) {}
    stopSelf()
  }

  private fun downloadBitmap(urlStr: String): Bitmap? {
    return CoverLoader.loadBitmap(this, urlStr)
  }

  override fun onDestroy() {
    isServiceStopped = true
    isServiceRunning = false
    isForegroundActive = false
    hasEnteredForegroundOnce = false
    pendingForegroundAck = false
    lastNotifiedKey = ""
    coverLoadJob?.cancel()
    serviceScope.cancel()
    updateLocks(false)
    try {
      val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      manager.cancel(NOTIFICATION_ID)
    } catch (_: Exception) {}
    mediaSession?.isActive = false
    mediaSession?.release()
    mediaSession = null
    super.onDestroy()
  }
}
