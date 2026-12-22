package com.descargador.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import kotlin.concurrent.thread

/**
 * Hace la descarga en segundo plano: sigue aunque cierres la app o apagues la pantalla,
 * y muestra el progreso (con botón Cancelar) en la barra de notificaciones.
 */
class DescargaService : Service() {

    companion object {
        const val ACCION_CANCELAR = "com.descargador.app.CANCELAR"
        const val CANAL_PROGRESO = "descargas"
        const val CANAL_LISTO = "listo"
        const val ID_PROGRESO = 11
        const val ID_FIN = 12
        private const val X_LINK = "link"
        private const val X_AUDIO = "audio"
        private const val X_FORMATO = "formato"
        private const val X_ALTURA = "altura"
        private const val X_LISTA = "lista"
        private val ITEM = Regex("Downloading item (\\d+) of (\\d+)")
        private val FORMATOS = Regex("Downloading \\d+ format\\(s\\): (\\S+)")
        private val DESTINO = Regex("\\[download] Destination: (.+)$")
        private val OBTENIENDO = Regex("^\\[(?!download)[\\w:]+] ")

        fun iniciar(ctx: Context, link: String, audio: Boolean, formato: String, altura: Int, lista: Boolean) {
            val i = Intent(ctx, DescargaService::class.java)
                .putExtra(X_LINK, link).putExtra(X_AUDIO, audio).putExtra(X_FORMATO, formato)
                .putExtra(X_ALTURA, altura).putExtra(X_LISTA, lista)
            ctx.startForegroundService(i)
        }
    }

    private var wake: PowerManager.WakeLock? = null
    private var trabajando = false
    private var ultimoAviso = 0L
    private var nombre = ""
    private var itemActual = 1
    private var itemTotal = 1
    private var streams = 1          // cuántas partes baja el video actual (video+audio = 2)
    private var streamActual = 0
    private var tPrimerDestino = 0L  // cuándo empezó a bajar de verdad (termina la fase "obteniendo datos")

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        if (i.action == ACCION_CANCELAR) {
            if (DescargaEstado.activa) {
                DescargaEstado.estado = "Cancelando..."
                DescargaEstado.avisar()
                Motor.cancelarDescarga()
            } else stopSelf()
            return START_NOT_STICKY
        }

        crearCanales()
        try {
            startForeground(ID_PROGRESO, notificacion("Preparando...", 0, true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) { /* sin aviso fijo: la descarga sigue igual mientras la app esté viva */ }

        if (trabajando) return START_NOT_STICKY
        trabajando = true
        DescargaEstado.activa = true

        val link = i.getStringExtra(X_LINK) ?: ""
        val audio = i.getBooleanExtra(X_AUDIO, false)
        val formato = i.getStringExtra(X_FORMATO) ?: "mp4"
        val altura = i.getIntExtra(X_ALTURA, 0)
        val lista = i.getBooleanExtra(X_LISTA, false)

        // Para que el celular no se "duerma" a mitad de la descarga con la pantalla apagada
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "descargador:descarga")
            wake?.acquire(6 * 60 * 60 * 1000L)
        } catch (e: Exception) { }

        thread { trabajo(link, audio, formato, altura, lista) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wake?.takeIf { it.isHeld }?.release() } catch (e: Exception) { }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notificaciones

    private fun crearCanales() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL_PROGRESO,
            "Descargas en curso", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CANAL_LISTO,
            "Descarga terminada", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun abrirApp(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notificacion(texto: String, pct: Int, indeterminado: Boolean): Notification {
        val cancelar = PendingIntent.getService(this, 1,
            Intent(this, DescargaService::class.java).setAction(ACCION_CANCELAR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val accion = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_cerrar), "Cancelar", cancelar).build()
        val b = Notification.Builder(this, CANAL_PROGRESO)
            .setSmallIcon(R.drawable.ic_stat_descarga)
            .setContentTitle(if (nombre.isNotBlank()) nombre else "Descargador")
            .setContentText(texto)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, pct.coerceIn(0, 100), indeterminado)
            .setContentIntent(abrirApp())
            .setCategory(Notification.CATEGORY_PROGRESS)
            .addAction(accion)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    /** Actualiza la pantalla (si está abierta) y la notificación, como mucho cada 0,5 s. */
    private fun refrescar(forzar: Boolean = false) {
        val ahora = SystemClock.elapsedRealtime()
        if (!forzar && ahora - ultimoAviso < 500) return
        ultimoAviso = ahora
        DescargaEstado.avisar()
        try {
            getSystemService(NotificationManager::class.java).notify(ID_PROGRESO,
                notificacion(DescargaEstado.estado, DescargaEstado.progreso, DescargaEstado.indeterminado))
        } catch (e: Exception) { }
    }

    private fun poner(texto: String, indeterminado: Boolean) {
        DescargaEstado.estado = texto
        DescargaEstado.indeterminado = indeterminado
        refrescar(forzar = true)
    }

    /**
     * Lee cada línea que escribe yt-dlp para mostrar en qué paso va:
     * obteniendo datos, bajando video, bajando audio, uniendo, convirtiendo...
     */
    private fun alProgreso(prog: Float, eta: Long, linea: String, lista: Boolean, audio: Boolean) {
        ITEM.find(linea)?.let {
            itemActual = it.groupValues[1].toIntOrNull() ?: itemActual
            itemTotal = (it.groupValues[2].toIntOrNull() ?: itemTotal).coerceAtLeast(1)
        }
        FORMATOS.find(linea)?.let {
            streams = it.groupValues[1].split('+').size.coerceAtLeast(1)
            streamActual = 0
        }
        DESTINO.find(linea)?.let {
            nombre = limpiarNombre(it.groupValues[1])
            streamActual++
            if (tPrimerDestino == 0L) tPrimerDestino = SystemClock.elapsedRealtime()
        }

        if (prog < 0f) {
            val etapa: String? = when {
                linea.contains("[Merger]") -> "Uniendo audio y video..."
                linea.contains("[ExtractAudio]") -> "Convirtiendo el audio..."
                linea.contains("[VideoConvertor]") || linea.contains("[VideoRemuxer]") -> "Convirtiendo el video..."
                linea.contains("[Fixup") -> "Ajustando el archivo..."
                streamActual == 0 && OBTENIENDO.containsMatchIn(linea) ->
                    if (lista) "Video $itemActual de $itemTotal  -  obteniendo datos..." else "Obteniendo datos del video..."
                else -> null
            }
            if (etapa != null && !(DescargaEstado.estado == etapa && DescargaEstado.indeterminado)) {
                poner(etapa, true)
            }
            return
        }

        // Cuando el video y el audio vienen por separado, la barra no vuelve a 0: el video cuenta el 90 % y el audio el 10 %
        val dosPartes = streams > 1 && !audio
        val frac = if (dosPartes) {
            if (streamActual <= 1) prog / 100f * 0.9f else 0.9f + prog / 100f * 0.1f
        } else prog / 100f
        val pct = if (lista) (((itemActual - 1) + frac) / itemTotal * 100f).toInt() else (frac * 100f).toInt()
        DescargaEstado.progreso = pct.coerceIn(0, 99)    // el 100 % solo cuando todo terminó de verdad
        DescargaEstado.indeterminado = false
        val parte = if (dosPartes) (if (streamActual <= 1) "video" else "audio") else ""
        val quedan = if (eta >= 0 && !lista) "  -  quedan ${eta}s" else ""
        DescargaEstado.estado = (if (lista) "Video $itemActual de $itemTotal  -  " else "") +
            (if (parte.isNotEmpty()) "Bajando $parte " else "") + "${prog.toInt()}%" + quedan
        refrescar()
    }

    private fun limpiarNombre(ruta: String): String {
        var n = File(ruta.trim()).name
        n = n.substringBeforeLast('.', n)
        n = n.replace(Regex("\\.f[\\w-]+$"), "")
        n = n.replace(Regex("\\s*\\[[\\w-]{6,}]$"), "")
        return n.take(80)
    }

    private fun seg(ms: Long) = "%.1fs".format(ms / 1000.0)

    // ------------------------------------------------------------------ trabajo

    private fun trabajo(link: String, audio: Boolean, f: String, h: Int, lista: Boolean) {
        val tmp = File(getExternalFilesDir(null), "tmp").apply { deleteRecursively(); mkdirs() }
        nombre = ""; itemActual = 1; itemTotal = 1; streams = 1; streamActual = 0; tPrimerDestino = 0L
        var titulo = ""
        var texto = ""
        val t0 = SystemClock.elapsedRealtime()
        try {
            poner("Preparando (la primera vez tarda unos segundos)...", true)
            Motor.esperarInicio()?.let { throw RuntimeException("No se pudo iniciar yt-dlp: $it") }
            if (Motor.actualizando()) {
                poner("Actualizando el motor de descarga (solo tarda un momento)...", true)
                Motor.esperarActualizacion(20_000)
            }
            poner("Obteniendo datos del video...", true)
            val t1 = SystemClock.elapsedRealtime()

            var ok = false
            var intento = 0
            var reparado = false
            var errorFinal: String? = null
            while (!ok && !DescargaEstado.cancelado && intento < 30) {   // yt-dlp reanuda lo ya bajado
                intento++
                try {
                    YoutubeDL.getInstance().execute(
                        request = Motor.pedido(link, audio, f, h, lista, tmp),
                        processId = Motor.PROCESO,
                        callback = { prog, eta, linea -> alProgreso(prog, eta, linea, lista, audio) })
                    ok = true
                } catch (e: Exception) {
                    if (DescargaEstado.cancelado) break
                    val m = e.message ?: ""
                    DescargaEstado.agregar(Motor.resumen(m))
                    if (!Motor.esErrorDeRed(m)) {
                        // Si no es el internet, a veces es que YouTube cambió algo: se actualiza yt-dlp y se prueba una vez más
                        if (!reparado) {
                            reparado = true
                            poner("Actualizando el motor de descarga y reintentando...", true)
                            if (Motor.actualizarAhora(application, 30 * 60 * 1000L)) continue
                        }
                        errorFinal = Motor.resumen(m)
                        break
                    }
                    for (s in 8 downTo 1) {
                        if (DescargaEstado.cancelado) break
                        poner("Sin conexión. Reintentando en ${s}s (intento $intento)...", true)
                        Thread.sleep(1000)
                    }
                }
            }
            val t2 = SystemClock.elapsedRealtime()

            // En una lista, aunque falle algún video se guardan los que sí terminaron
            val debeGuardar = ok || (lista && !DescargaEstado.cancelado)
            if (debeGuardar) poner("Guardando en Descargas...", true)
            val guardados = if (debeGuardar) guardar(tmp) else 0
            val t3 = SystemClock.elapsedRealtime()

            when {
                ok -> {
                    DescargaEstado.progreso = 100
                    titulo = "Descarga terminada"
                    texto = "$guardados archivo(s) en Descargas/Descargador"
                    DescargaEstado.estado = "¡Listo! $texto"
                    // Resumen de tiempos: sirve para ver en qué paso se demora
                    val datos = if (!lista && tPrimerDestino >= t1) "Datos ${seg(tPrimerDestino - t1)} · " else ""
                    val bajada = if (!lista && tPrimerDestino >= t1) seg(t2 - tPrimerDestino) else seg(t2 - t1)
                    DescargaEstado.agregar("Tiempos: Preparación ${seg(t1 - t0)} · ${datos}Descarga y proceso $bajada · Guardado ${seg(t3 - t2)}")
                }
                DescargaEstado.cancelado -> { DescargaEstado.estado = "Cancelado" }
                guardados > 0 -> {
                    titulo = "Descarga terminada con errores"
                    texto = "Se guardaron $guardados archivo(s); algunos fallaron"
                    DescargaEstado.estado = texto
                }
                errorFinal != null -> {
                    titulo = "No se pudo descargar"
                    texto = "Abre la app para ver el detalle"
                    DescargaEstado.estado = "Falló. Revisa el detalle abajo."
                }
                else -> {
                    titulo = "No se pudo descargar"
                    texto = "No se pudo completar tras varios intentos"
                    DescargaEstado.estado = texto
                }
            }
        } catch (e: Exception) {
            DescargaEstado.agregar(Motor.resumen(e.message ?: e.toString()))
            DescargaEstado.estado = "Falló. Revisa el detalle abajo."
            titulo = "No se pudo descargar"
            texto = "Abre la app para ver el detalle"
        } finally {
            terminar(titulo, texto)
        }
    }

    private fun terminar(titulo: String, texto: String) {
        DescargaEstado.indeterminado = false
        DescargaEstado.activa = false
        trabajando = false
        DescargaEstado.avisar()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) { }
        if (titulo.isNotBlank()) {
            try {
                val n = Notification.Builder(this, CANAL_LISTO)
                    .setSmallIcon(R.drawable.ic_stat_descarga)
                    .setContentTitle(titulo)
                    .setContentText(texto)
                    .setContentIntent(abrirApp())
                    .setAutoCancel(true)
                    .build()
                getSystemService(NotificationManager::class.java).notify(ID_FIN, n)
            } catch (e: Exception) { }
        }
        stopSelf()
    }

    /** Mueve los archivos terminados a Descargas/Descargador (visible en cualquier gestor de archivos). */
    private fun guardar(tmp: File): Int {
        var n = 0
        val fragmento = Regex("\\.f[\\w-]+\\.[A-Za-z0-9]+$")   // restos de video/audio sin unir
        val archivos = tmp.walkTopDown().filter {
            it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") &&
                !it.name.endsWith(".temp") && !fragmento.containsMatchIn(it.name)
        }.toList()
        val total = archivos.sumOf { it.length() }.coerceAtLeast(1L)
        var copiado = 0L
        val buf = ByteArray(1 shl 20)      // bloques de 1 MB: mucho más rápido que el estándar para archivos grandes

        for (f in archivos) {
            val mime = when (f.extension.lowercase()) {
                "mp4" -> "video/mp4"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"
                "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; "opus" -> "audio/ogg"
                "flac" -> "audio/flac"; "wav" -> "audio/wav"; else -> "application/octet-stream"
            }
            val sub = f.parentFile?.relativeTo(tmp)?.path ?: ""
            val carpeta = if (sub.isNotEmpty() && sub != ".") "Download/Descargador/$sub" else "Download/Descargador"
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, carpeta)
                put(MediaStore.Downloads.IS_PENDING, 1)     // no aparece en la galería hasta que termine de copiarse
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: continue
            var bien = false
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    f.inputStream().use { ins ->
                        while (true) {
                            val r = ins.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                            copiado += r
                            DescargaEstado.progreso = (copiado * 100 / total).toInt().coerceIn(0, 99)
                            DescargaEstado.indeterminado = false
                            DescargaEstado.estado = "Guardando en Descargas...  ${DescargaEstado.progreso}%"
                            refrescar()
                        }
                    }
                    bien = true
                }
            } catch (e: Exception) {
                DescargaEstado.agregar("No se pudo guardar ${f.name}: ${e.message}")
            }
            if (bien) {
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                f.delete(); n++
            } else {
                try { contentResolver.delete(uri, null, null) } catch (e: Exception) { }
            }
        }
        return n
    }
}
