package com.edgarguitarist.lince

import android.content.Context
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/** yt-dlp + ffmpeg embebidos (youtubedl-android). */
object Motor {
    /**
     * Desde un teléfono (IPv4, sin cookies) YouTube responde «Sign in to confirm you're not a bot» a los clientes por
     * defecto. Medido el 2026-10-17 en el teléfono: `web_embedded` da todas las calidades (hasta 2160p) y `mweb`
     * cubre los videos que no se dejan insertar (solo hasta 360p).
     */
    const val YT_CLIENTES = "youtube:player_client=web_embedded,mweb"

    /**
     * Sin el manifiesto HLS (un pedido menos): la descarga usa `formats=dashy`, no HLS.
     * Para analizar basta `web_embedded`: `mweb` suma dos pedidos (~0,8 s) y solo se usa si el video no se deja insertar. */
    private const val YT_RAPIDO = "youtube:player_client=web_embedded;skip=hls"

    private val mutexInicio = Mutex()
    private val mutexUpdate = Mutex()
    @Volatile private var iniciado = false

    suspend fun iniciar(ctx: Context) = mutexInicio.withLock {
        if (iniciado) return@withLock
        withContext(Dispatchers.IO) {
            YoutubeDL.getInstance().init(ctx.applicationContext)
            FFmpeg.getInstance().init(ctx.applicationContext)
            Aria2c.getInstance().init(ctx.applicationContext)
            runCatching { MotorJs.iniciar(ctx) }
        }
        iniciado = true
    }

    /** Los sitios cambian seguido: yt-dlp se actualiza solo una vez al día. Devuelve true si cambió. */
    suspend fun actualizar(ctx: Context, forzar: Boolean = false): Boolean = mutexUpdate.withLock {
        iniciar(ctx)
        val prefs = ctx.getSharedPreferences("motor", Context.MODE_PRIVATE)
        val ultima = prefs.getLong("ultima_actualizacion", 0)
        if (!forzar && System.currentTimeMillis() - ultima < 24 * 3600_000L) return@withLock false
        withContext(Dispatchers.IO) {
            runCatching {
                val r = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
                prefs.edit().putLong("ultima_actualizacion", System.currentTimeMillis()).apply()
                // Con un yt-dlp nuevo, los sitios que iban por el navegador (más lento) merecen otro intento.
                if (r == YoutubeDL.UpdateStatus.DONE) prefs.edit().remove("hosts_navegador").apply()
                r == YoutubeDL.UpdateStatus.DONE
            }.getOrDefault(false)
        }
    }

    fun version(ctx: Context): String? = runCatching { YoutubeDL.getInstance().versionName(ctx) }.getOrNull()

    private val reVideo = Regex("""\.(mp4|m4v|webm|mkv|mov)$""", RegexOption.IGNORE_CASE)

    /** Un enlace directo a un archivo de video: basta un HEAD (~0,2 s), sin arrancar Python ni yt-dlp. */
    private suspend fun directo(url: String): Analisis? {
        val ruta = runCatching { java.net.URL(url).path }.getOrNull() ?: return null
        if (!reVideo.containsMatchIn(ruta)) return null
        // Si el servidor no contesta el HEAD (pide sesión o cabeceras), que lo intente yt-dlp.
        val tam = withContext(Dispatchers.IO) { Navegador.tamano(url, url) } ?: return null
        val archivo = ruta.substringAfterLast('/')
        val formato = Formato("directo", archivo.substringAfterLast('.').lowercase(), null, null, null, tam, url)
        return Analisis.Unico(
            Video(url, archivo.substringBeforeLast('.').ifBlank { "Video" }, null, null, null, listOf(formato), emptyList(), directo = true)
        )
    }

    /** Título y miniatura para mostrar mientras se analiza. Solo YouTube: su oEmbed contesta en ~0,2 s. */
    suspend fun previa(url: String): Pair<String, String?>? = withContext(Dispatchers.IO) {
        if (!esYoutube(url)) return@withContext null
        runCatching {
            val c = java.net.URL("https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode(url, "UTF-8"))
                .openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            val j = try {
                JSONObject(c.inputStream.bufferedReader().readText())
            } finally {
                c.disconnect()
            }
            j.getString("title") to j.optString("thumbnail_url").takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    suspend fun analizar(ctx: Context, url: String): Analisis {
        Fotos.directa(url)?.let { return it }
        directo(url)?.let { return it }
        val tuit = Fotos.tuit(url)
        if (tuit != null && tuit.videos.isEmpty() && tuit.imagenes.isNotEmpty()) return Analisis.Imagenes(tuit.titulo, url, tuit.imagenes)
        val r = analizarPagina(ctx, url, tuit)
        // La actualización diaria de yt-dlp, ahora que el análisis ya no compite con ella por la red.
        (ctx.applicationContext as? Lince)?.scope?.launch { runCatching { actualizar(ctx.applicationContext) } }
        // Un tuit con video y fotos: el video sale de yt-dlp y las fotos quedan a mano en la hoja.
        return if (r is Analisis.Unico && tuit != null) Analisis.Unico(r.video.copy(imagenes = tuit.imagenes)) else r
    }

    /** Las fotos de la página de un video ya analizado; si no hay, su miniatura. */
    suspend fun imagenes(ctx: Context, v: Video): Analisis.Imagenes? {
        if (v.imagenes.isNotEmpty()) return Analisis.Imagenes(v.titulo, v.url, v.imagenes)
        val web = if (esYoutube(v.url) || esX(v.url)) null else Navegador.analizar(ctx, v.url, soloImagenes = true) as? Analisis.Imagenes
        return web ?: v.miniatura?.let { Analisis.Imagenes(v.titulo, v.url, listOf(Imagen(it))) }
    }

    private suspend fun analizarPagina(ctx: Context, url: String, tuit: Fotos.Tuit?): Analisis {
        // Los sitios donde yt-dlp ya fue bloqueado van directo al navegador: ahorra los segundos del intento fallido
        // (y, si la app recién abre, no espera a que arranque Python).
        val host = runCatching { java.net.URI(url).host.removePrefix("www.").removePrefix("m.") }.getOrNull()
        val prefs = ctx.getSharedPreferences("motor", Context.MODE_PRIVATE)
        val conNavegador = prefs.getStringSet("hosts_navegador", emptySet())!!
        if (host != null && host in conNavegador && !sinNavegador(url)) {
            Navegador.analizar(ctx, url)?.let { return it }
        }
        iniciar(ctx)
        return try {
            analizarUnaVez(url)
        } catch (e: Exception) {
            tuit?.let { deTuit(it) }?.let { return it }
            // Primero el navegador (sitios que bloquean a yt-dlp por su huella TLS, o publicaciones de fotos, donde
            // yt-dlp no encuentra ningún video); si tampoco, puede ser un
            // yt-dlp viejo: se actualiza y se reintenta una vez.
            if (!sinNavegador(url)) Navegador.analizar(ctx, url)?.let {
                // Solo se recuerda el sitio si dio un video: una publicación de fotos no dice que yt-dlp esté bloqueado.
                if (host != null && it is Analisis.Unico) prefs.edit().putStringSet("hosts_navegador", conNavegador + host).apply()
                return it
            }
            if (actualizar(ctx, forzar = true)) analizarUnaVez(url) else throw e
        }
    }

    /** Los videos de un tuit que yt-dlp no pudo analizar (los sensibles piden sesión). */
    private suspend fun deTuit(t: Fotos.Tuit): Analisis? {
        if (t.videos.size > 1) {
            return Analisis.Lista(t.titulo, t.videos.mapIndexed { i, v -> Entrada(v.formatos[0].url!!, "${t.titulo} (${i + 1})", v.duracion) })
        }
        val v = t.videos.firstOrNull() ?: return null
        val f = v.formatos[0]
        val tam = withContext(Dispatchers.IO) { Navegador.tamano(f.url!!, v.url) }
        return Analisis.Unico(v.copy(formatos = listOf(f.copy(tam = tam))))
    }

    private suspend fun analizarUnaVez(url: String): Analisis {
        val r = try {
            analizarCon(url, YT_RAPIDO)
        } catch (e: Exception) {
            if (!esYoutube(url)) throw e
            null
        }
        val sinFormatos = r is Analisis.Unico && r.video.formatos.none { it.alto != null }
        return if (r == null || (sinFormatos && esYoutube(url))) analizarCon(url, YT_CLIENTES) else r
    }

    /**
     * Sitios donde el navegador no sirve de plan B. YouTube: solo se quedaba 30 s esperando (por ejemplo, ante un 429).
     * TikTok: su `<video>` es un `blob:`, así que daba la portada como «imagen» o la animación del logo como video; y con
     * esto último el sitio quedaba en `hosts_navegador` y ningún TikTok volvía a bajar como video.
     * X: sin sesión solo muestra la miniatura, y difuminada si el tuit es sensible.
     */
    private fun sinNavegador(url: String) = esYoutube(url) || esDe(url, "tiktok.com") || esX(url)

    private fun esYoutube(url: String) = esDe(url, "youtu.be") || esDe(url, "youtube.com")

    private fun esX(url: String) = esDe(url, "x.com") || esDe(url, "twitter.com")

    private fun esDe(url: String, sitio: String) = runCatching { java.net.URI(url).host }.getOrNull()
        ?.let { it == sitio || it.endsWith(".$sitio") } == true

    private suspend fun analizarCon(url: String, clientes: String): Analisis = withContext(Dispatchers.IO) {
        val req = YoutubeDLRequest(url).apply {
            addOption("-J")
            addOption("--flat-playlist")
            addOption("--no-playlist") // un enlace watch?v=…&list=… es el video, no la lista
            addOption("--no-warnings")
            addOption("--extractor-args", clientes)
            MotorJs.opciones(this)
        }
        val json = JSONObject(YoutubeDL.getInstance().execute(req).out)
        parsear(json, url)
    }

    private fun JSONObject.str(k: String): String? = optString(k, "").takeIf { it.isNotBlank() && it != "null" }
    private fun JSONObject.num(k: String): Double? = if (has(k) && !isNull(k)) optDouble(k).takeIf { !it.isNaN() } else null

    private fun parsear(j: JSONObject, url: String): Analisis {
        if (j.optString("_type") == "playlist") {
            val arr = j.optJSONArray("entries")
            val entradas = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                val e = arr!!.optJSONObject(i) ?: return@mapNotNull null
                val u = e.str("url") ?: e.str("webpage_url") ?: return@mapNotNull null
                Entrada(u, e.str("title") ?: u, e.num("duration"))
            }
            return Analisis.Lista(j.str("title") ?: "Lista", entradas)
        }
        val dur = j.num("duration")
        val fArr = j.optJSONArray("formats")
        val formatos = (0 until (fArr?.length() ?: 0)).mapNotNull { i ->
            val f = fArr!!.optJSONObject(i) ?: return@mapNotNull null
            if (f.str("format_note")?.contains("storyboard") == true || f.str("ext") == "mhtml") return@mapNotNull null
            val tbr = f.num("tbr")
            val tam = f.num("filesize")?.toLong()
                ?: f.num("filesize_approx")?.toLong()
                ?: if (tbr != null && dur != null) (tbr * 1000 / 8 * dur).toLong() else null
            Formato(
                id = f.str("format_id") ?: return@mapNotNull null,
                ext = f.str("ext") ?: "",
                alto = f.num("height")?.toInt(),
                vcodec = f.str("vcodec"),
                acodec = f.str("acodec"),
                tam = tam,
            )
        }
        return Analisis.Unico(
            Video(
                url = j.str("webpage_url") ?: url,
                titulo = j.str("title") ?: "Sin título",
                miniatura = j.str("thumbnail"),
                duracion = dur,
                autor = j.str("uploader") ?: j.str("channel"),
                formatos = formatos,
                subtitulos = subtitulos(j),
                // Las deja el plugin lince_tiktok.py en las publicaciones de fotos.
                imagenes = j.optJSONArray("_lince_fotos")?.let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONObject(it)?.str("url") }.map { Imagen(it) }
                }.orEmpty(),
            )
        )
    }

    private fun subtitulos(j: JSONObject): List<Subtitulo> {
        val out = mutableListOf<Subtitulo>()
        j.optJSONObject("subtitles")?.let { s ->
            s.keys().forEach { k -> if (k != "live_chat") out += Subtitulo(k, nombreIdioma(k, s), false) }
        }
        // Los automáticos de YouTube traen cien traducciones: solo se ofrecen español, inglés y el idioma del video.
        val idioma = j.str("language")
        j.optJSONObject("automatic_captions")?.let { s ->
            s.keys().forEach { k ->
                val base = k.substringBefore('-')
                val util = base == "es" || base == "en" || base == idioma
                if (util && out.none { it.codigo == k }) {
                    out += Subtitulo(k, nombreIdioma(k, s) + " (automático)", true)
                }
            }
        }
        return out.sortedWith(compareBy({ !it.codigo.startsWith("es") }, { it.automatico }, { it.nombre }))
    }

    private fun nombreIdioma(k: String, s: JSONObject): String {
        val n = s.optJSONArray(k)?.optJSONObject(0)?.str("name")
        if (n != null) return n
        val loc = Locale.forLanguageTag(k)
        return loc.getDisplayName(Locale.forLanguageTag("es")).replaceFirstChar { it.uppercase() }.ifBlank { k }
    }
}
