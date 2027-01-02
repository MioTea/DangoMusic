package me.sorihiko.dango.music

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.DangoMusic
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.lyrics.Lyrics

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地音乐源：只读取用户配置的目录，不联网；NeteaseTrack 只保存 hash 生成的 nativeId 和元数据，
 * 真实路径只在本对象内部映射，也不会广播进一起听歌房间。
 */
object LocalMusic {
    const val PLAYLIST_ID = -163_007L
    private const val INDEX_FILE = "local_music.json"

    enum class AddResult { ADDED, DUPLICATE, EMPTY, NOT_FOUND, NOT_DIRECTORY, ERROR }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Dango-LocalMusic").apply { isDaemon = true } }
    private val scanSerial = AtomicInteger()
    private val lock = Any()
    private val pathByKey = ConcurrentHashMap<String, Path>()

    @Volatile private var loaded = false
    @Volatile private var initialScanRequested = false
    @Volatile private var dataDir: Path? = null
    @Volatile private var overrideDir: Path? = null

    @Volatile var folders: List<String> = emptyList()
        private set
    @Volatile var tracks: List<NeteaseTrack> = emptyList()
        private set
    @Volatile var scanning = false
        private set
    @Volatile var status = ""
        private set
    /** 扫描 / 目录变化后递增，界面据此刷新当前音源歌单 */
    @Volatile var version = 0
        private set

    private fun resolveDir(): Path? = overrideDir ?: try { DangoMusic.instance.platform.configDir } catch (_: Exception) { null }

    internal fun useDataDir(dir: Path?) {
        synchronized(lock) {
            overrideDir = dir
            loaded = false
            initialScanRequested = false
            dataDir = null
            folders = emptyList()
            tracks = emptyList()
            pathByKey.clear()
            scanning = false
            status = ""
            scanSerial.incrementAndGet()
            version++
        }
    }

    fun ensureLoaded() {
        var scan = false
        synchronized(lock) {
            if (!loaded) {
                loaded = true
                val dir = resolveDir()
                if (dir != null) {
                    dataDir = dir
                    try { loadIndex(dir) } catch (e: Exception) { DangoLogger.warn("Local music cache load failed: {}", e.toString()) }
                }
            }
            if (!initialScanRequested && folders.isNotEmpty() && !scanning) {
                initialScanRequested = true
                scan = true
            }
        }
        if (scan) scanAsync()
    }

    private fun expandedPath(input: String): Path? {
        var s = input.trim().trim('"', '\'')
        if (s.isEmpty()) return null
        if (s == "~" || s.startsWith("~/") || s.startsWith("~\\")) {
            val home = System.getProperty("user.home").orEmpty()
            if (home.isNotEmpty()) s = home + s.substring(1)
        }
        return try { Paths.get(s).toAbsolutePath().normalize() } catch (_: Exception) { null }
    }

    private fun canonical(path: Path): Path = try { path.toRealPath() } catch (_: Exception) { path.toAbsolutePath().normalize() }

    private fun samePath(a: String, b: String): Boolean {
        val pa = try { canonical(Paths.get(a)) } catch (_: Exception) { null } ?: return a == b
        val pb = try { canonical(Paths.get(b)) } catch (_: Exception) { null } ?: return a == b
        val windows = System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)
        return if (windows) pa.toString().equals(pb.toString(), ignoreCase = true) else pa == pb
    }

    fun addFolder(input: String): AddResult {
        ensureLoaded()
        val path = expandedPath(input) ?: return if (input.isBlank()) AddResult.EMPTY else AddResult.ERROR
        return try {
            if (!Files.exists(path)) return AddResult.NOT_FOUND
            if (!Files.isDirectory(path)) return AddResult.NOT_DIRECTORY
            val normalized = path.toRealPath().toString()
            synchronized(lock) {
                if (folders.any { samePath(it, normalized) }) return AddResult.DUPLICATE
                folders = folders + normalized
                status = ""
                saveIndex()
            }
            scanAsync()
            AddResult.ADDED
        } catch (_: Exception) {
            AddResult.ERROR
        }
    }

    fun removeFolder(folder: String) {
        ensureLoaded()
        synchronized(lock) {
            val removed = folders.filter { samePath(it, folder) }
            if (removed.isEmpty()) return
            folders = folders.filterNot { samePath(it, folder) }
            val roots = removed.mapNotNull { try { canonical(Paths.get(it)) } catch (_: Exception) { null } }
            val keptPaths = HashMap<String, Path>()
            val keptTracks = ArrayList<NeteaseTrack>()
            for (t in tracks) {
                val p = pathByKey[t.key] ?: continue
                if (roots.any { p.startsWith(it) }) continue
                keptPaths[t.key] = p
                keptTracks += t
            }
            pathByKey.clear()
            pathByKey.putAll(keptPaths)
            tracks = keptTracks
            saveIndex()
            version++
        }
        if (folders.isNotEmpty()) scanAsync() else {
            scanSerial.incrementAndGet()
            scanning = false
        }
    }

    fun rescan() {
        ensureLoaded()
        if (folders.isEmpty()) {
            status = ""
            return
        }
        scanAsync()
    }

    fun scanAsync() {
        val snapshot = folders.mapNotNull { try { Paths.get(it) } catch (_: Exception) { null } }
        val serial = scanSerial.incrementAndGet()
        scanning = true
        status = ""
        version++
        worker.execute {
            var failure = ""
            val entries = try {
                LocalMusicScanner.scan(snapshot) { serial == scanSerial.get() }
            } catch (e: Exception) {
                failure = e.javaClass.simpleName
                emptyList()
            }
            if (serial != scanSerial.get()) return@execute
            synchronized(lock) {
                val nextPaths = HashMap<String, Path>()
                val nextTracks = ArrayList<NeteaseTrack>()
                for (entry in entries) {
                    nextPaths[entry.track.key] = entry.path
                    nextTracks += entry.track
                }
                pathByKey.clear()
                pathByKey.putAll(nextPaths)
                tracks = nextTracks
                scanning = false
                status = if (failure.isEmpty()) "" else "Local scan failed: $failure"
                version++
                saveIndex()
            }
        }
    }

    private fun loadIndex(dir: Path) {
        val file = dir.resolve(INDEX_FILE)
        if (!Files.isRegularFile(file)) return
        val root = JsonParser().parse(String(Files.readAllBytes(file), StandardCharsets.UTF_8)) as? JsonObject ?: return
        val folderList = ArrayList<String>()
        root.getAsJsonArray("folders")?.forEach { el ->
            if (el.isJsonPrimitive) {
                val s = el.asString.trim()
                if (s.isNotEmpty()) folderList += s
            }
        }
        folders = folderList.distinct()
        val restored = ArrayList<NeteaseTrack>()
        val restoredPaths = HashMap<String, Path>()
        root.getAsJsonArray("tracks")?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val pathText = o.get("path")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val nativeId = o.get("nativeId")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val path = try { Paths.get(pathText).toAbsolutePath().normalize() } catch (_: Exception) { return@forEach }
            if (!Files.isRegularFile(path)) return@forEach
            val name = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
                ?: path.fileName?.toString()?.substringBeforeLast('.', path.fileName.toString()) ?: return@forEach
            val artists = o.getAsJsonArray("artists")?.mapNotNull { a -> a.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } }.orEmpty()
            val album = o.get("albumName")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val duration = o.get("durationMs")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            val track = NeteaseTrack(
                MusicSources.stableId(MusicSource.LOCAL, nativeId), name, artists, duration, "",
                MusicSource.LOCAL, nativeId, nativeId, "",
            ).apply { albumName = album }
            restoredPaths[track.key] = path
            restored += track
        }
        pathByKey.clear()
        pathByKey.putAll(restoredPaths)
        tracks = restored
        version++
    }

    private fun saveIndex() {
        val dir = dataDir ?: return
        try {
            Files.createDirectories(dir)
            val root = JsonObject()
            root.add("folders", JsonArray().apply { folders.forEach { add(JsonPrimitive(it)) } })
            root.add("tracks", JsonArray().apply {
                for (t in tracks) {
                    val p = pathByKey[t.key] ?: continue
                    var mtime = 0L
                    var size = 0L
                    try {
                        mtime = Files.getLastModifiedTime(p).toMillis()
                        size = Files.size(p)
                    } catch (_: Exception) {}
                    add(JsonObject().apply {
                        addProperty("path", p.toString())
                        addProperty("mtime", mtime)
                        addProperty("size", size)
                        addProperty("nativeId", t.nativeId)
                        addProperty("name", t.name)
                        add("artists", JsonArray().apply { t.artists.forEach { add(JsonPrimitive(it)) } })
                        addProperty("albumName", t.albumName)
                        addProperty("durationMs", t.durationMs)
                    })
                }
            })
            val target = dir.resolve(INDEX_FILE)
            val tmp = dir.resolve("$INDEX_FILE.tmp")
            Files.write(tmp, root.toString().toByteArray(StandardCharsets.UTF_8))
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            DangoLogger.warn("Local music cache save failed: {}", e.toString())
        }
    }

    fun search(query: String): List<NeteaseTrack> {
        ensureLoaded()
        val tokens = query.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        return tracks.filter { t ->
            val hay = buildString {
                append(t.name.lowercase(Locale.ROOT)).append(' ')
                append(t.artists.joinToString(" ").lowercase(Locale.ROOT)).append(' ')
                append(t.albumName.lowercase(Locale.ROOT))
            }
            tokens.all { it in hay }
        }
    }

    fun playlist(): NeteasePlaylist? {
        ensureLoaded()
        if (folders.isEmpty()) return null
        return NeteasePlaylist(PLAYLIST_ID, I18n.text("Local music"), tracks.size, "", true)
    }

    fun playlistTracks(): List<NeteaseTrack> {
        ensureLoaded()
        return tracks
    }

    fun lyrics(track: NeteaseTrack): Lyrics? {
        ensureLoaded()
        if (track.source != MusicSource.LOCAL) return null
        val path = pathByKey[track.key] ?: return null
        return try { LocalLyrics.lyrics(path) } catch (_: Exception) { null }
    }

    /** 只在 MusicPlayer 的加载线程调用；不联网、不把路径写入曲目对象。 */
    fun readBytes(track: NeteaseTrack): ByteArray? {
        ensureLoaded()
        if (track.source != MusicSource.LOCAL) return null
        val path = pathByKey[track.key] ?: return null
        return try {
            if (!Files.isRegularFile(path)) return null
            val size = Files.size(path)
            val ext = LocalAudioMetadata.extension(path)
            val limit = if (ext == "flac") LocalAudioMetadata.MAX_FLAC_BYTES else LocalAudioMetadata.MAX_FILE_BYTES
            if (size <= 0L || size > limit) return null
            Files.readAllBytes(path)
        } catch (_: Exception) {
            null
        }
    }
}

/** 本地音乐作为第四个音源接入 Library / 搜索 / 播放栏；不提供 login / liked / playlist 写入。 */
object LocalMusicSource : MusicSourceApi {
    override val source = MusicSource.LOCAL
    override val libraryWarning: String get() = ""
    override fun search(query: String): List<NeteaseTrack> = LocalMusic.search(query)
    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? = null
    override fun lyrics(track: NeteaseTrack): Lyrics? = LocalMusic.lyrics(track)
    override fun playlists(): List<NeteasePlaylist> = listOfNotNull(LocalMusic.playlist())
    override fun recommend(): List<NeteasePlaylist> = listOfNotNull(LocalMusic.playlist())
    override fun playlistTracks(id: Long): List<NeteaseTrack> =
        if (id == LocalMusic.PLAYLIST_ID) LocalMusic.playlistTracks() else emptyList()
}
