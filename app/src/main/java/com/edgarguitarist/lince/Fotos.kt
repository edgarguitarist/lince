package com.edgarguitarist.lince

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Las fotos que se consiguen sin abrir la página: un enlace directo a una imagen y los tuits. */
object Fotos {
    private val reImagen = Regex("""\.(jpe?g|png|webp|gif|avif|bmp)$""", RegexOption.IGNORE_CASE)
    private val reTuit = Regex("""https?://(?:www\.|mobile\.)?(?:twitter|x)\.com/[^/]+/status/(\d+)""")

    /** El enlace ya es una imagen: no hay nada que analizar. */
    fun directa(url: String): Analisis.Imagenes? {
        val ruta = runCatching { URL(url).path }.getOrNull() ?: return null
        if (!reImagen.containsMatchIn(ruta)) return null
        return Analisis.Imagenes(ruta.substringAfterLast('/').substringBeforeLast('.').ifBlank { "Imagen" }, url, listOf(Imagen(url)))
    }

    /** `videos` trae la URL directa del MP4 de X en su mejor calidad, por si yt-dlp no puede con el tuit. */
    class Tuit(val titulo: String, val imagenes: List<Imagen>, val videos: List<Video>)

    /**
     * X no muestra los tuits sin iniciar sesión, y los marcados como sensibles tampoco se los da a yt-dlp. La API de
     * vxtwitter entrega fotos y videos de todos; la de tuits insertados de X responde 403 (medido el 2026-12-27).
     * Devuelve null si el enlace no es un tuit o la API falla.
     */
    suspend fun tuit(url: String): Tuit? = withContext(Dispatchers.IO) {
        val id = reTuit.find(url)?.groupValues?.get(1) ?: return@withContext null
        runCatching {
            // Sin User-Agent de navegador: con él, Cloudflare responde 403.
            val c = URL("https://api.vxtwitter.com/i/status/$id").openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            val j = try {
                JSONObject(c.inputStream.bufferedReader().readText())
            } finally {
                c.disconnect()
            }
            val medios = j.optJSONArray("media_extended")
            val (fotos, videos) = (0 until (medios?.length() ?: 0)).mapNotNull { medios!!.optJSONObject(it) }
                .filter { it.optString("url").startsWith("http") }
                .partition { it.optString("type") == "image" }
            val imagenes = fotos.map { it.getString("url") }.map { Imagen("$it?name=orig", "$it?name=small") }
            val autor = j.optString("user_name")
            val texto = j.optString("text").substringBefore("https://t.co/").substringBefore("http://t.co/").trim()
            val titulo = listOf(autor, texto).filter { it.isNotBlank() }.joinToString(": ").ifBlank { "Tuit $id" }
            Tuit(titulo, imagenes, videos.map { v ->
                val alto = v.optJSONObject("size")?.optInt("height")?.takeIf { it > 0 }
                Video(
                    url = url,
                    titulo = titulo,
                    miniatura = v.optString("thumbnail_url").takeIf { it.startsWith("http") },
                    duracion = v.optDouble("duration_millis").takeIf { it > 0 }?.div(1000),
                    autor = autor,
                    formatos = listOf(Formato("tuit", "mp4", alto, null, null, null, v.getString("url"))),
                    subtitulos = emptyList(),
                    directo = true,
                )
            })
        }.getOrNull()
    }
}
