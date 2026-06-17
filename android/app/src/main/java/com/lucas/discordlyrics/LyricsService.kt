package com.lucas.discordlyrics

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Servico em primeiro plano: le a musica tocando, busca a letra e atualiza o Discord. */
class LyricsService : Service() {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, buildNotification("Iniciando..."))
        if (job == null) job = scope.launch { loop() }
        return START_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        val token = Prefs.token(this)
        if (token.isNotBlank()) Net.updateStatus(token, null)
        super.onDestroy()
    }

    private fun hasNotificationAccess(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        return flat.contains(packageName)
    }

    private suspend fun loop() {
        val token = Prefs.token(this)
        val minIntervalMs = Prefs.interval(this) * 1000L
        val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val comp = ComponentName(this, MediaListenerService::class.java)

        var currentSong = ""
        var lines: List<Net.Line> = emptyList()
        var sent: String? = null
        var lastSent = 0L
        var lastNote = ""

        while (scope.isActive) {
            var note: String
            var desired: String? = null
            var canSend = false

            if (token.isBlank()) {
                note = "Sem token - abra o app e cole o seu token"
            } else if (!hasNotificationAccess()) {
                note = "Sem acesso a notificacoes - toque aqui para conceder"
            } else {
                canSend = true
                try {
                    val ctrl = msm.getActiveSessions(comp).firstOrNull {
                        it.playbackState?.state == PlaybackState.STATE_PLAYING
                    }
                    if (ctrl == null) {
                        note = "Nenhuma musica tocando"
                    } else {
                        val md = ctrl.metadata
                        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                        val pos = (ctrl.playbackState?.position ?: 0L) / 1000.0
                        val song = "$title|$artist"
                        if (song != currentSong) {
                            currentSong = song
                            lines = Net.fetchLyrics(title, artist)
                        }
                        var active: String? = null
                        for (l in lines) {
                            if (l.time <= pos + 0.5) active = l.text else break
                        }
                        desired = if (!active.isNullOrBlank()) {
                            "🎵 $active"
                        } else {
                            val (dt, da) = Net.clean(title, artist)
                            (if (da.isNotBlank()) "🎵 $dt - $da" else "🎵 $dt").take(100)
                        }
                        note = desired
                    }
                } catch (e: SecurityException) {
                    canSend = false
                    note = "Sem acesso a notificacoes - toque aqui para conceder"
                } catch (e: Exception) {
                    note = "Erro: " + (e.message ?: e.javaClass.simpleName)
                }
            }

            if (canSend) {
                val now = System.currentTimeMillis()
                if (desired != sent && now - lastSent >= minIntervalMs) {
                    sent = desired
                    lastSent = now
                    val code = Net.updateStatus(token, desired)
                    when {
                        code == 401 -> note = "Token invalido (401) - troque o token no app"
                        code == 429 -> note = "Muitas requisicoes (429) - aumente o intervalo"
                        code in 200..299 && desired != null -> note = "No Discord: $desired"
                        code !in 200..299 && code != -1 -> note = "Discord respondeu $code"
                        code == -1 -> note = "Sem internet?"
                    }
                }
            }

            if (note != lastNote) {
                lastNote = note
                notify(note)
            }
            delay(1000)
        }
    }

    private fun notify(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val ch = "lyrics"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(ch, "Discord Lyrics", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, ch)
            .setContentTitle("Discord Lyrics")
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_note)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        fun start(ctx: Context) {
            val i = Intent(ctx, LyricsService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, LyricsService::class.java))
        }
    }
}
