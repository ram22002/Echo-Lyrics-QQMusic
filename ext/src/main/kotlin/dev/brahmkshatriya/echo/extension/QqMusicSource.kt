package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * QQ Music. Search and lyric data both go through musicu.fcg. The lyric payload is a hex
 * encoded QRC document (triple DES + zlib) or a base64 LRC. Both hosts timed out from the
 * audit network, so the implementation is transcribed from the reference client and is
 * marked BLOCKED rather than verified.
 */
internal class QqMusicSource : LyricsSource {

    private val throttle = Throttle(500)

    override suspend fun search(track: Track, settings: Settings?): List<Lyrics> {
        val query = track.query()
        if (query.title.isBlank() || query.artist.isBlank()) return emptyList()
        throttle.await()
        val keyword = listOf(track.title, query.artist).joinToString(" ")
        val payload = buildJsonObject {
            putJsonObject("comm") {
                put("ct", 11)
                put("cv", "1003006")
                put("v", "1003006")
                put("uin", "0")
            }
            putJsonObject("req_0") {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicDesktop")
                putJsonObject("param") {
                    put("query", keyword)
                    put("num_per_page", 10)
                    put("page_num", 1)
                    put("search_type", 0)
                }
            }
        }
        val body = runCatching {
            Http.postJson(MUSICU, payload.toString(), HEADERS)
        }.getOrNull() ?: return emptyList()
        val items = runCatching {
            Http.json(body).obj()?.obj("req_0")?.obj("data")?.obj("body")?.arr("item_song").objects()
        }.getOrNull() ?: return emptyList()

        return items.mapNotNull { item ->
            val id = item.long("id") ?: return@mapNotNull null
            val title = item.str("title") ?: return@mapNotNull null
            val artist = item.arr("singer").objects().mapNotNull { it.str("name") }.joinToString("/")
            val album = item.obj("album")?.str("name").orEmpty()
            val duration = item.long("interval") ?: 0L
            Triple(item, Candidate(title, artist, album, duration), id)
        }.filter { Match.accept(query, it.second) }
            .sortedByDescending { Match.score(query, it.second) }
            .take(6)
            .map { (item, candidate, id) ->
                Lyrics(
                    id = "qqmusic:$id",
                    title = candidate.title,
                    subtitle = candidate.artist + " • QQ Music",
                    lyrics = null,
                    extras = mapOf(
                        "id" to id.toString(),
                        "mid" to item.str("mid").orEmpty(),
                        "title" to candidate.title,
                        "artist" to candidate.artist,
                        "album" to candidate.album,
                        "interval" to candidate.durationSec.toString(),
                    ),
                )
            }
    }

    override suspend fun load(lyrics: Lyrics, settings: Settings?): Lyrics {
        val id = lyrics.extras["id"] ?: throw LyricsException("QQ candidate is missing its song id")
        val payload = buildJsonObject {
            putJsonObject("comm") {
                put("ct", 11)
                put("cv", "1003006")
                put("v", "1003006")
                put("uin", "0")
            }
            putJsonObject("req_0") {
                put("module", "music.musichallSong.PlayLyricInfo")
                put("method", "GetPlayLyricInfo")
                putJsonObject("param") {
                    put("songID", id.toLongOrNull() ?: 0L)
                    put("songName", encode(lyrics.extras["title"].orEmpty()))
                    put("albumName", encode(lyrics.extras["album"].orEmpty()))
                    put("singerName", encode(lyrics.extras["artist"].orEmpty()))
                    put("crypt", 1)
                    put("qrc", 1)
                    put("trans", 1)
                    put("roma", 1)
                    put("cv", 2111)
                    put("ct", 19)
                    put("lrc_t", 0)
                    put("qrc_t", 0)
                    put("roma_t", 0)
                    put("trans_t", 0)
                    put("type", 0)
                    put("interval", lyrics.extras["interval"]?.toLongOrNull() ?: 0L)
                }
            }
        }
        throttle.await()
        val body = Http.postJson(MUSICU, payload.toString(), HEADERS)
        val data = Http.json(body).obj()?.obj("req_0")?.obj("data")
            ?: throw LyricsException("QQ Music returned no lyric data")

        val decoded = decode(data.str("lyric").orEmpty())
        if (decoded.isNotBlank()) {
            val lines = parseQrc(decoded).ifEmpty { Lrc.parse(decoded) }
            if (lines.isNotEmpty()) return lyrics.copy(lyrics = timed(lines, lines.any { it.words.size > 1 }))
        }
        val plainText = decode(data.str("trans").orEmpty())
        if (plainText.isNotBlank()) {
            val lines = Lrc.parsePlain(plainText)
            if (lines.isNotEmpty()) return lyrics.copy(lyrics = plain(lines.joinToString("\n")))
        }
        throw LyricsException("QQ Music has no lyrics for this song")
    }

    private fun encode(text: String): String =
        if (text.isBlank()) "" else Codec.encode(text.toByteArray(Charsets.UTF_8))

    /** Hex QRC (3DES + zlib) or base64 LRC. */
    internal fun decode(raw: String): String {
        if (raw.isBlank()) return ""
        val bytes = Codec.hex(raw)
        if (bytes.isNotEmpty() && bytes.size % 8 == 0) {
            runCatching {
                val cipher = Cipher.getInstance("DESede/ECB/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(QRC_KEY.toByteArray(Charsets.UTF_8), "DESede"))
                val decrypted = cipher.doFinal(bytes)
                val inflater = Inflater()
                inflater.setInput(decrypted)
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (!inflater.finished()) {
                    val read = inflater.inflate(buffer)
                    if (read == 0) break
                    out.write(buffer, 0, read)
                }
                inflater.end()
                String(out.toByteArray(), Charsets.UTF_8)
            }.onSuccess { if (it.isNotBlank()) return it }
        }
        return String(Codec.base64(raw), Charsets.UTF_8)
    }

    companion object {
        private const val MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        private val QRC_KEY = "!@#)(*" + '$' + "%123ZXC!@!@#)(NHL"
        private val HEADERS = mapOf(
            "Referer" to "https://y.qq.com/",
            "Content-Type" to "application/json",
        )

        fun settings(): List<Setting> = emptyList()
    }
}

private val QRC_LINE = Regex("""^\[(\d+),(\d+)](.*)$""")
private val QRC_WORD = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")

/** QRC and YRC share the [lineStart,lineDur](wordStart,wordDur,0)text layout. */
internal fun parseQrc(text: String): List<Line> {
    val lines = mutableListOf<Line>()
    for (raw in text.lines()) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
        val match = QRC_LINE.find(trimmed) ?: continue
        val start = match.groupValues[1].toLongOrNull() ?: continue
        val duration = match.groupValues[2].toLongOrNull() ?: 0L
        val body = match.groupValues[3]
        val words = QRC_WORD.findAll(body).mapNotNull { word ->
            val wordStart = word.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val wordDuration = word.groupValues[2].toLongOrNull() ?: 0L
            val content = word.groupValues[3]
            if (content.isEmpty()) null else Word(wordStart, wordStart + maxOf(wordDuration, 1L), content)
        }.toList()
        val textContent = if (words.isNotEmpty()) words.joinToString("") { it.text }.trim()
        else QRC_WORD.replace(body, "").trim()
        if (textContent.isEmpty()) continue
        lines += Line(start, start + maxOf(duration, 1L), textContent, words)
    }
    return Lrc.withEnds(lines.sortedBy { it.startMs }, 0L)
}
