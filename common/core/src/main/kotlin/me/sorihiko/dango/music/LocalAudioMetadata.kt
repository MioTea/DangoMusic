package me.sorihiko.dango.music

import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale

internal class LocalAudioInfo(
    val title: String,
    val artists: List<String>,
    val album: String,
    val durationMs: Long,
    val format: String,
    val bitrateKbps: Int,
)

/**
 * 本地音乐元数据读取（MP3 ID3v2/ID3v1、FLAC STREAMINFO/VorbisComment、Ogg Vorbis comment）。
 * 只读文件头 / 元数据区，不整首解码；解析失败回退文件名。不依赖第三方标签库。
 */
internal object LocalAudioMetadata {
    const val MAX_FILE_BYTES = 128L * 1024 * 1024
    const val MAX_FLAC_BYTES = 64L * 1024 * 1024
    private val EXTENSIONS = setOf("mp3", "flac", "ogg")
    private val ARTIST_SPLIT = Regex("\\s*(?:/|;|、)\\s*")

    fun extension(path: Path): String = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()

    fun isSupportedExtension(path: Path): Boolean = extension(path) in EXTENSIONS

    private fun fallbackTitle(path: Path): String {
        val name = path.fileName?.toString().orEmpty()
        return name.substringBeforeLast('.', name).ifBlank { name }.ifBlank { "Unknown" }
    }

    /** 返回 null 表示不是播放器真正支持的格式（例如 Ogg Opus / 伪装扩展名）。 */
    fun read(path: Path): LocalAudioInfo? {
        val ext = extension(path)
        if (ext !in EXTENSIONS) return null
        val size = try { Files.size(path) } catch (_: Exception) { return null }
        if (size <= 0L || size > MAX_FILE_BYTES) return null
        if (ext == "flac" && size > MAX_FLAC_BYTES) return null
        val fallback = fallbackTitle(path)
        return try {
            when (ext) {
                "flac" -> readFlac(path, size, fallback)
                "ogg" -> readOgg(path, size, fallback)
                else -> readMp3(path, size, fallback)
            }
        } catch (_: Exception) {
            // 元数据解析异常：MP3 回退文件名；FLAC / Ogg 只在文件头确实是支持格式时才保留
            val headerOk = when (ext) {
                "mp3" -> true
                "flac" -> hasMagic(path, "fLaC")
                else -> hasOggVorbis(path)
            }
            if (!headerOk) return null
            LocalAudioInfo(fallback, emptyList(), "", 0L, ext, 0)
        }
    }

    private fun hasMagic(path: Path, magic: String): Boolean = try {
        RandomAccessFile(path.toFile(), "r").use { raf ->
            val b = ByteArray(magic.length)
            if (Files.size(path) < b.size) false else {
                raf.readFully(b)
                String(b, Charsets.ISO_8859_1) == magic
            }
        }
    } catch (_: Exception) {
        false
    }

    private fun hasOggVorbis(path: Path): Boolean = try {
        RandomAccessFile(path.toFile(), "r").use { raf ->
            val size = Files.size(path)
            val n = minOf(size, 128L * 1024L).toInt()
            val b = ByteArray(n)
            if (n > 0) raf.readFully(b)
            if (n < 32 || String(b, 0, 4, Charsets.ISO_8859_1) != "OggS") false
            else {
                val segments = b[26].toInt() and 255
                val packet = 27 + segments
                packet + 7 <= b.size && b[packet] == 1.toByte() && String(b, packet + 1, 6, Charsets.US_ASCII) == "vorbis"
            }
        }
    } catch (_: Exception) {
        false
    }

    private fun clean(value: String): String =
        value.replace("\uFEFF", "").replace('\u0000', ' ').filter { it == '\t' || it >= ' ' }.trim().take(512)

    private fun splitArtists(raw: String): List<String> =
        raw.split(ARTIST_SPLIT).map(::clean).filter { it.isNotEmpty() }.distinct()

    private class Id3Info(val title: String, val artists: List<String>, val album: String, val audioOffset: Long)

    private fun synchsafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 127) shl 21) or ((bytes[offset + 1].toInt() and 127) shl 14) or
            ((bytes[offset + 2].toInt() and 127) shl 7) or (bytes[offset + 3].toInt() and 127)

    private fun readMp3(path: Path, size: Long, fallback: String): LocalAudioInfo {
        var title = ""
        var artists = emptyList<String>()
        var album = ""
        var audioOffset = 0L
        RandomAccessFile(path.toFile(), "r").use { raf ->
            val head = ByteArray(10)
            if (size >= 10) {
                raf.readFully(head)
                if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
                    val major = head[3].toInt() and 255
                    val flags = head[5].toInt() and 255
                    if (major in 2..4) {
                        val tagSize = synchsafe(head, 6)
                        val footer = if (major == 4 && (flags and 0x10) != 0) 10 else 0
                        val end = minOf(size, 10L + tagSize)
                        audioOffset = minOf(size, end + footer)
                        val tags = readId3Frames(raf, major, 10L, end)
                        title = tags[0]
                        artists = splitArtists(tags[1])
                        album = clean(tags[2])
                    }
                }
            }
            if (title.isEmpty() || artists.isEmpty()) {
                val v1 = readId3v1(raf, size)
                if (title.isEmpty()) title = v1[0]
                if (artists.isEmpty()) artists = splitArtists(v1[1])
            }
        }
        val prefixLen = minOf(size - audioOffset, 512L * 1024L).coerceAtLeast(0L).toInt()
        val prefix = ByteArray(prefixLen)
        RandomAccessFile(path.toFile(), "r").use { raf ->
            if (prefixLen > 0) {
                raf.seek(audioOffset)
                raf.readFully(prefix)
            }
        }
        val frame = MpegAudio.findFirstFrame(prefix, 0, prefix.size, true) ?: MpegAudio.findFirstFrame(prefix, 0, prefix.size, false)
        var duration = 0L
        var bitrate = frame?.bitrateKbps ?: 0
        if (frame != null) {
            frame.xingFrames?.let { frames ->
                if (frames > 0 && frame.sampleRate > 0) duration = frames * frame.samplesPerFrame * 1000L / frame.sampleRate
            }
            if (duration <= 0L && bitrate > 0) {
                var audioBytes = size - audioOffset
                RandomAccessFile(path.toFile(), "r").use { raf ->
                    if (size >= 128) {
                        raf.seek(size - 128)
                        val tag = ByteArray(3)
                        raf.readFully(tag)
                        if (tag[0] == 'T'.code.toByte() && tag[1] == 'A'.code.toByte() && tag[2] == 'G'.code.toByte()) audioBytes -= 128
                    }
                }
                if (audioBytes > 0) duration = audioBytes * 8L / bitrate
            }
        }
        if (title.isEmpty()) title = fallback
        return LocalAudioInfo(title, artists, album, duration.coerceAtLeast(0L), "mp3", bitrate)
    }

    private fun readId3Frames(raf: RandomAccessFile, major: Int, start: Long, end: Long): Array<String> {
        var title = ""
        var artist = ""
        var album = ""
        val headerSize = if (major == 2) 6 else 10
        var pos = start
        var frames = 0
        while (pos + headerSize <= end && frames++ < 256) {
            raf.seek(pos)
            val h = ByteArray(headerSize)
            raf.readFully(h)
            val idLen = if (major == 2) 3 else 4
            val id = String(h, 0, idLen, Charsets.ISO_8859_1)
            if (id.any { it.code !in 48..57 && it.code !in 65..90 }) break
            val size = when (major) {
                2 -> ((h[3].toInt() and 255) shl 16) or ((h[4].toInt() and 255) shl 8) or (h[5].toInt() and 255)
                3 -> ((h[4].toInt() and 255) shl 24) or ((h[5].toInt() and 255) shl 16) or ((h[6].toInt() and 255) shl 8) or (h[7].toInt() and 255)
                else -> {
                    val bytes = byteArrayOf(h[4], h[5], h[6], h[7])
                    if (bytes.any { (it.toInt() and 0x80) != 0 }) break
                    synchsafe(bytes, 0)
                }
            }
            if (size <= 0) break
            val dataStart = pos + headerSize
            if (dataStart + size > end) break
            val wanted = when (id) {
                "TIT2", "TT2" -> 0
                "TPE1", "TP1" -> 1
                "TALB", "TAL" -> 2
                else -> -1
            }
            if (wanted >= 0 && when (wanted) { 0 -> title.isEmpty(); 1 -> artist.isEmpty(); else -> album.isEmpty() }) {
                val readSize = minOf(size.toLong(), 65536L).toInt()
                val data = ByteArray(readSize)
                raf.readFully(data)
                val text = decodeId3Text(data)
                when (wanted) {
                    0 -> title = text
                    1 -> artist = text
                    2 -> album = text
                }
            }
            pos = dataStart + size
        }
        return arrayOf(clean(title), artist, clean(album))
    }

    private fun decodeId3Text(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val encoding = data[0].toInt() and 255
        val payload = if (data.size > 1) data.copyOfRange(1, data.size) else ByteArray(0)
        val text = try {
            when (encoding) {
                0 -> String(payload, Charsets.ISO_8859_1)
                1 -> String(payload, Charsets.UTF_16)
                2 -> String(payload, Charsets.UTF_16BE)
                3 -> String(payload, Charsets.UTF_8)
                else -> String(payload, Charsets.ISO_8859_1)
            }
        } catch (_: Exception) {
            String(payload, Charsets.ISO_8859_1)
        }
        return clean(text.trimEnd('\u0000'))
    }

    private fun readId3v1(raf: RandomAccessFile, size: Long): Array<String> {
        if (size < 128) return arrayOf("", "")
        return try {
            raf.seek(size - 128)
            val b = ByteArray(128)
            raf.readFully(b)
            if (b[0] != 'T'.code.toByte() || b[1] != 'A'.code.toByte() || b[2] != 'G'.code.toByte()) return arrayOf("", "")
            val title = String(b, 3, 30, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
            val artist = String(b, 33, 30, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
            arrayOf(clean(title), clean(artist))
        } catch (_: Exception) {
            arrayOf("", "")
        }
    }

    private fun readFlac(path: Path, size: Long, fallback: String): LocalAudioInfo? {
        var title = ""
        var artists = emptyList<String>()
        var album = ""
        var duration = 0L
        var rate = 0
        var channels = 0
        RandomAccessFile(path.toFile(), "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (magic[0] != 'f'.code.toByte() || magic[1] != 'L'.code.toByte() || magic[2] != 'a'.code.toByte() || magic[3] != 'C'.code.toByte()) return null
            var pos = 4L
            var blocks = 0
            var last = false
            while (!last && pos + 4 <= size && blocks++ < 128) {
                raf.seek(pos)
                val h = ByteArray(4)
                raf.readFully(h)
                last = (h[0].toInt() and 0x80) != 0
                val type = h[0].toInt() and 0x7f
                val length = ((h[1].toInt() and 255) shl 16) or ((h[2].toInt() and 255) shl 8) or (h[3].toInt() and 255)
                val dataPos = pos + 4
                if (dataPos + length > size) break
                if (type == 0 && length == 34) {
                    val info = ByteArray(34)
                    raf.readFully(info)
                    val packed = ByteBuffer.wrap(info, 10, 8).long
                    rate = (packed ushr 44).toInt()
                    channels = ((packed ushr 41) and 7).toInt() + 1
                    val total = packed and ((1L shl 36) - 1)
                    if (rate > 0 && total > 0) duration = total * 1000L / rate
                } else if (type == 4 && length in 1..1_048_576) {
                    val data = ByteArray(length)
                    raf.readFully(data)
                    try {
                        val entries = parseVorbisCommentEntries(data).orEmpty()
                        title = entries.firstOrNull { it.first == "TITLE" }?.second.orEmpty()
                        artists = entries.filter { it.first == "ARTIST" }.map { it.second }.flatMap(::splitArtists)
                        album = entries.firstOrNull { it.first == "ALBUM" }?.second.orEmpty()
                    } catch (_: Exception) {
                        // 元数据块损坏：回退文件名，继续保留可解析的 STREAMINFO
                    }
                }
                pos = dataPos + length
            }
        }
        if (title.isEmpty()) title = fallback
        val kbps = if (duration > 0 && size > 0) Math.round(size * 8.0 / duration).toInt() else 0
        return LocalAudioInfo(clean(title), artists.map(::clean).filter { it.isNotEmpty() }, clean(album), duration, "flac", kbps)
    }

    private fun parseVorbisCommentEntries(data: ByteArray): List<Pair<String, String>>? {
        if (data.size < 8) return null
        var p = 0
        fun u32(): Long {
            if (p + 4 > data.size) throw IllegalArgumentException("truncated")
            val v = (data[p].toLong() and 255) or ((data[p + 1].toLong() and 255) shl 8) or
                ((data[p + 2].toLong() and 255) shl 16) or ((data[p + 3].toLong() and 255) shl 24)
            p += 4
            return v
        }
        val vendorLong = u32()
        if (vendorLong < 0 || vendorLong > data.size - p) return null
        val vendor = vendorLong.toInt()
        p += vendor
        val count = u32()
        if (count < 0 || count > 100_000) return null
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until count.toInt()) {
            val lenLong = u32()
            if (lenLong < 0 || lenLong > data.size - p) break
            val len = lenLong.toInt()
            val text = String(data, p, len, Charsets.UTF_8)
            p += len
            val eq = text.indexOf('=')
            if (eq <= 0) continue
            val key = text.substring(0, eq).trim().uppercase(Locale.ROOT)
            val value = text.substring(eq + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) out += key to value
        }
        return out
    }

    private fun readOgg(path: Path, size: Long, fallback: String): LocalAudioInfo? {
        val prefixLen = minOf(size, 512L * 1024L).toInt()
        val prefix = ByteArray(prefixLen)
        RandomAccessFile(path.toFile(), "r").use { raf ->
            raf.readFully(prefix)
        }
        var serial = 0
        var rate = 0
        var channels = 0
        var sawVorbis = false
        var commentPacket: ByteArray? = null
        var packet = ByteArrayOutputStream()
        var packetIndex = 0
        var pageOffset = 0
        var pages = 0
        while (pageOffset + 27 <= prefix.size && pages++ < 96 && packetIndex < 3) {
            if (prefix[pageOffset] != 'O'.code.toByte() || prefix[pageOffset + 1] != 'g'.code.toByte() ||
                prefix[pageOffset + 2] != 'g'.code.toByte() || prefix[pageOffset + 3] != 'S'.code.toByte()) break
            if ((prefix[pageOffset + 5].toInt() and 255) != 0) break
            val pageSerial = ByteBuffer.wrap(prefix, pageOffset + 14, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val segments = prefix[pageOffset + 26].toInt() and 255
            val bodyStart = pageOffset + 27 + segments
            if (bodyStart > prefix.size) break
            var bodyPos = bodyStart
            var bodyLen = 0
            for (i in 0 until segments) bodyLen += prefix[pageOffset + 27 + i].toInt() and 255
            if (bodyPos + bodyLen > prefix.size) break
            for (i in 0 until segments) {
                val segLen = prefix[pageOffset + 27 + i].toInt() and 255
                if (bodyPos + segLen > prefix.size) break
                packet.write(prefix, bodyPos, segLen)
                bodyPos += segLen
                if (segLen < 255) {
                    val bytes = packet.toByteArray()
                    packet = ByteArrayOutputStream()
                    val index = packetIndex++
                    if (index == 0) {
                        if (bytes.size < 16 || bytes[0] != 1.toByte() ||
                            String(bytes, 1, 6, Charsets.US_ASCII) != "vorbis") return null
                        sawVorbis = true
                        serial = pageSerial
                        channels = bytes[11].toInt() and 255
                        rate = ByteBuffer.wrap(bytes, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        if (rate !in 8000..192000) return null
                    } else if (index == 1) {
                        if (bytes.isNotEmpty() && bytes[0] == 3.toByte() &&
                            bytes.size >= 7 && String(bytes, 1, 6, Charsets.US_ASCII) == "vorbis") {
                            commentPacket = bytes
                        }
                    }
                    if (packetIndex >= 3) break
                }
            }
            pageOffset = bodyStart + bodyLen
        }
        if (!sawVorbis) return null
        var title = ""
        var artists = emptyList<String>()
        var album = ""
        commentPacket?.let { packetBytes ->
            try {
                val entries = parseVorbisCommentEntries(packetBytes.copyOfRange(7, packetBytes.size)).orEmpty()
                title = entries.firstOrNull { it.first == "TITLE" }?.second.orEmpty()
                artists = entries.filter { it.first == "ARTIST" }.map { it.second }.flatMap(::splitArtists)
                album = entries.firstOrNull { it.first == "ALBUM" }?.second.orEmpty()
            } catch (_: Exception) {
                // 注释块坏了：保留时长，标题回退文件名
            }
        }
        // 最后一个 Ogg 页的 granule position 就是总样本数；只读文件尾部，不扫整首
        var granule = -1L
        val tailLen = minOf(size, 131_072L).toInt()
        if (tailLen >= 27) {
            val tail = ByteArray(tailLen)
            RandomAccessFile(path.toFile(), "r").use { raf ->
                raf.seek(size - tailLen)
                raf.readFully(tail)
            }
            var p = 0
            while (p + 27 <= tail.size) {
                if (tail[p] == 'O'.code.toByte() && tail[p + 1] == 'g'.code.toByte() &&
                    tail[p + 2] == 'g'.code.toByte() && tail[p + 3] == 'S'.code.toByte() &&
                    (tail[p + 5].toInt() and 255) == 0) {
                    val pageSerial = ByteBuffer.wrap(tail, p + 14, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (pageSerial == serial) {
                        val g = ByteBuffer.wrap(tail, p + 6, 8).order(ByteOrder.LITTLE_ENDIAN).long
                        if (g > granule) granule = g
                    }
                }
                p++
            }
        }
        val duration = if (granule > 0 && rate > 0) granule * 1000L / rate else 0L
        if (title.isEmpty()) title = fallback
        val kbps = if (duration > 0 && size > 0) Math.round(size * 8.0 / duration).toInt() else 0
        return LocalAudioInfo(clean(title), artists.map(::clean).filter { it.isNotEmpty() }.distinct(), clean(album), duration, "ogg", kbps)
    }
}

/** 同目录同名 .lrc 歌词（大小写不敏感兜底）；纯本地读取，不联网。 */
internal object LocalLyrics {
    fun find(audio: Path): Path? {
        val name = audio.fileName?.toString() ?: return null
        val base = name.substringBeforeLast('.', name)
        val directName = "$base.lrc"
        val dir = audio.parent ?: return null
        val direct = dir.resolve(directName)
        if (Files.isRegularFile(direct)) return direct
        val stream = try { Files.list(dir) } catch (_: Exception) { return null }
        return try {
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().equals(directName, ignoreCase = true) }
                .findFirst().orElse(null)
        } catch (_: Exception) {
            null
        } finally {
            try { stream.close() } catch (_: Exception) {}
        }
    }

    fun readText(audio: Path): String? {
        val file = find(audio) ?: return null
        return try {
            decodeText(Files.readAllBytes(file))
        } catch (_: Exception) {
            null
        }
    }

    fun lyrics(audio: Path): Lyrics? {
        val text = readText(audio) ?: return null
        val lines = try { LyricsProvider.parseLrc(text) } catch (_: Exception) { emptyList() }
        return if (lines.isEmpty()) null else Lyrics(lines, "Local")
    }

    internal fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            try {
                if (Charset.isSupported("GBK")) String(bytes, Charset.forName("GBK")) else String(bytes, Charsets.ISO_8859_1)
            } catch (_: Exception) {
                String(bytes, Charsets.ISO_8859_1)
            }
        }
    }
}

internal class LocalLibraryEntry(val path: Path, val track: NeteaseTrack, val mtime: Long, val size: Long)

internal object LocalMusicScanner {
    const val MAX_FILES = 5000

    fun trackId(path: Path): String {
        val normalized = path.toAbsolutePath().normalize().toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return "lh_" + digest.joinToString("") { "%02x".format(it.toInt() and 255) }.take(32)
    }

    fun scan(folders: List<Path>, active: () -> Boolean = { true }): List<LocalLibraryEntry> {
        val seen = HashSet<String>()
        val out = ArrayList<LocalLibraryEntry>()
        for (root in folders) {
            if (!active() || out.size >= MAX_FILES) break
            if (!Files.isDirectory(root)) continue
            val stream = try { Files.walk(root) } catch (_: Exception) { continue }
            try {
                val paths = stream.iterator()
                while (paths.hasNext() && out.size < MAX_FILES) {
                    if (!active()) break
                    val path = try { paths.next() } catch (_: Exception) { break }
                    if (path == root) continue
                    val name = path.fileName?.toString() ?: continue
                    if (name.startsWith(".")) continue
                    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) continue
                    if (!LocalAudioMetadata.isSupportedExtension(path)) continue
                    val id = trackId(path)
                    if (!seen.add(id)) continue
                    val mtime: Long
                    val size: Long
                    try {
                        mtime = Files.getLastModifiedTime(path).toMillis()
                        size = Files.size(path)
                    } catch (_: Exception) { continue }
                    val info = try { LocalAudioMetadata.read(path) } catch (_: Exception) { null } ?: continue
                    val title = info.title.ifBlank { name.substringBeforeLast('.', name) }
                    val track = NeteaseTrack(
                        MusicSources.stableId(MusicSource.LOCAL, id),
                        title,
                        info.artists,
                        info.durationMs,
                        "",
                        MusicSource.LOCAL,
                        id,
                        id,
                        "",
                    ).apply { albumName = info.album }
                    val storedPath = try { path.toRealPath() } catch (_: Exception) { path.toAbsolutePath().normalize() }
                    out += LocalLibraryEntry(storedPath, track, mtime, size)
                }
            } catch (_: Exception) {
                // 单个目录无权限 / 遍历中断：保留之前已经扫到的文件
            } finally {
                try { stream.close() } catch (_: Exception) {}
            }
        }
        out.sortBy { it.path.toString().lowercase(Locale.ROOT) }
        return out
    }
}
