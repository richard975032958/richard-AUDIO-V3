package com.offline.player

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Size
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private var player by mutableStateOf<MediaController?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlayerService::class.java))).buildAsync()
        future.addListener({ if (!future.isCancelled) player = future.get() }, mainExecutor)
        val system = resources.configuration.uiMode and 48 == 32
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        setContent {
            var dark by remember { mutableStateOf(prefs.getBoolean("dark", system)) }
            MaterialTheme(if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding()) {
                        App { dark = !dark; prefs.edit().putBoolean("dark", dark).apply() }
                    }
                }
            }
        }
    }

    override fun onDestroy() { player?.release(); super.onDestroy() }

    private fun item(s: Song) = MediaItem.Builder().setMediaId("${s.id}").setMediaMetadata(
        MediaMetadata.Builder().setTitle(s.title).setArtist(s.artist).setAlbumTitle(s.album).build()).build()

    private fun ringtone(s: Song) {
        if (!Settings.System.canWrite(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        RingtoneManager.setActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE, songUri(s.id))
        Toast.makeText(this, "Ringtone set", Toast.LENGTH_SHORT).show()
    }

    @Composable
    fun App(toggleTheme: () -> Unit) {
        val store = remember { Db.get(this) }
        val scope = rememberCoroutineScope()
        val marks by store.marks().collectAsState(emptyList())
        val edits by store.edits().collectAsState(emptyList())
        var raw by remember { mutableStateOf(emptyList<Song>()) }
        val need = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        var allowed by remember { mutableStateOf(checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED) }
        var rescan by remember { mutableStateOf(0) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            allowed = checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED
        }
        LaunchedEffect(Unit) {
            ask.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(need, Manifest.permission.POST_NOTIFICATIONS) else arrayOf(need))
        }
        LaunchedEffect(allowed, rescan) { if (allowed) raw = withContext(Dispatchers.IO) { scan(this@MainActivity) } }
        val songs = remember(raw, edits) {
            val m = edits.associateBy { it.songId }
            raw.map { s -> m[s.id]?.let { s.copy(title = it.title, artist = it.artist, album = it.album) } ?: s }
        }
        val byId = remember(songs) { songs.associateBy { it.id } }

        var id by remember { mutableStateOf(0L) }
        var playing by remember { mutableStateOf(false) }
        var pos by remember { mutableStateOf(0L) }
        var dur by remember { mutableStateOf(0L) }
        var queue by remember { mutableStateOf(emptyList<Long>()) }
        LaunchedEffect(player) {
            while (true) {
                player?.let { p ->
                    id = p.currentMediaItem?.mediaId?.toLongOrNull() ?: 0
                    playing = p.isPlaying; pos = p.currentPosition; dur = p.duration.coerceAtLeast(0)
                    queue = (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId.toLong() }
                }
                delay(500)
            }
        }

        var tab by remember { mutableStateOf(0) }
        var group by remember { mutableStateOf<String?>(null) }
        var query by remember { mutableStateOf("") }
        var sort by remember { mutableStateOf(0) }
        var full by remember { mutableStateOf(false) }
        var picking by remember { mutableStateOf<Song?>(null) }
        var editing by remember { mutableStateOf<Song?>(null) }
        val tabs = listOf("Songs", "Albums", "Artists", "Folders", "Playlists", "Favourites", "Recent", "Queue")
        val favs = marks.filter { it.list == "fav" }.map { it.songId }.toSet()

        fun play(list: List<Song>, i: Int) { player?.run { setMediaItems(list.map(::item), i, 0); prepare(); play() } }
        fun toggleFav(s: Song) = scope.launch { if (s.id in favs) store.remove(Mark("fav", s.id)) else store.add(Mark("fav", s.id)) }

        val current = byId[id]
        if (full && current != null) {
            BackHandler { full = false }
            NowPlaying(current, playing, pos, dur, current.id in favs, { toggleFav(current) }) { full = false }
            return
        }
        BackHandler(group != null) { group = null }

        Column(Modifier.fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextField(query, { query = it }, Modifier.weight(1f), placeholder = { Text("Search") }, singleLine = true)
                TextButton({ sort = (sort + 1) % 3 }) { Text(listOf("A-Z", "Artist", "New")[sort]) }
                TextButton({ rescan++ }) { Text("↻") }
                TextButton(toggleTheme) { Text("◐") }
            }
            ScrollableTabRow(tab, edgePadding = 0.dp) {
                tabs.forEachIndexed { i, t -> Tab(tab == i, { tab = i; group = null }) { Text(t, Modifier.padding(12.dp)) } }
            }
            if (!allowed) Button({ ask.launch(arrayOf(need)) }, Modifier.padding(16.dp)) { Text("Allow access to music") }

            val key: (Song) -> String = { when (tab) { 1 -> it.album; 2 -> it.artist; else -> it.folder } }
            val groups = when (tab) {
                1, 2, 3 -> songs.map(key).distinct().sorted()
                4 -> marks.filter { it.list.startsWith("pl:") }.map { it.list.drop(3) }.distinct()
                else -> null
            }
            if (groups != null && group == null) {
                LazyColumn(Modifier.weight(1f)) {
                    items(groups.filter { it.contains(query, true) }) {
                        Text(it, Modifier.fillMaxWidth().clickable { group = it; query = "" }.padding(16.dp))
                    }
                }
            } else {
                val base = when (tab) {
                    0 -> songs
                    4 -> marks.filter { it.list == "pl:$group" }.mapNotNull { byId[it.songId] }
                    5 -> songs.filter { it.id in favs }
                    6 -> marks.filter { it.list == "recent" }.reversed().take(50).mapNotNull { byId[it.songId] }
                    7 -> queue.mapNotNull { byId[it] }
                    else -> songs.filter { key(it) == group }
                }
                val found = base.filter { "${it.title} ${it.artist} ${it.album}".contains(query, true) }
                val list = if (tab >= 6) found else when (sort) {
                    0 -> found.sortedBy { it.title.lowercase() }
                    1 -> found.sortedBy { it.artist.lowercase() }
                    else -> found.sortedByDescending { it.added }
                }
                LazyColumn(Modifier.weight(1f)) {
                    itemsIndexed(list) { i, s ->
                        var menu by remember { mutableStateOf(false) }
                        SongRow(s, s.id == id, { if (tab == 7) { player?.seekTo(queue.indexOf(s.id), 0); player?.play() } else play(list, i) }) {
                            Box {
                                TextButton({ menu = true }) { Text("⋮") }
                                DropdownMenu(menu, { menu = false }) {
                                    @Composable fun entry(t: String, f: () -> Unit) = DropdownMenuItem({ Text(t) }, { menu = false; f() })
                                    entry(if (s.id in favs) "Remove favourite" else "Add favourite") { toggleFav(s) }
                                    entry("Play next") { player?.run { addMediaItem(if (mediaItemCount == 0) 0 else currentMediaItemIndex + 1, item(s)); prepare() } }
                                    entry("Add to queue") { player?.run { addMediaItem(item(s)); prepare() } }
                                    entry("Add to playlist") { picking = s }
                                    if (tab == 4) entry("Remove from playlist") { scope.launch { store.remove(Mark("pl:$group", s.id)) } }
                                    if (tab == 7) entry("Remove from queue") { player?.removeMediaItem(queue.indexOf(s.id)) }
                                    entry("Edit info") { editing = s }
                                    entry("Set as ringtone") { ringtone(s) }
                                }
                            }
                        }
                    }
                }
            }
            if (current != null) SongRow(current, true, { full = true }) {
                TextButton({ player?.run { if (isPlaying) pause() else play() } }) { Text(if (playing) "Pause" else "Play") }
                TextButton({ player?.seekToNext() }) { Text("Next") }
            }
        }

        picking?.let { s ->
            var name by remember { mutableStateOf("") }
            fun add(n: String) { scope.launch { store.add(Mark("pl:$n", s.id)) }; picking = null }
            AlertDialog({ picking = null }, { TextButton({ if (name.isNotBlank()) add(name.trim()) }) { Text("Create") } }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TextField(name, { name = it }, placeholder = { Text("New playlist") })
                    marks.map { it.list }.filter { it.startsWith("pl:") }.distinct().forEach { TextButton({ add(it.drop(3)) }) { Text(it.drop(3)) } }
                }
            })
        }
        editing?.let { s ->
            var t by remember { mutableStateOf(s.title) }
            var a by remember { mutableStateOf(s.artist) }
            var b by remember { mutableStateOf(s.album) }
            AlertDialog({ editing = null }, { TextButton({ scope.launch { store.save(Edit(s.id, t, a, b)) }; editing = null }) { Text("Save") } }, text = {
                Column {
                    TextField(t, { t = it }, label = { Text("Title") })
                    TextField(a, { a = it }, label = { Text("Artist") })
                    TextField(b, { b = it }, label = { Text("Album") })
                }
            })
        }
    }

    @Composable
    fun Art(id: Long, modifier: Modifier) {
        val c = LocalContext.current
        val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, id) {
            value = withContext(Dispatchers.IO) { runCatching { c.contentResolver.loadThumbnail(songUri(id), Size(512, 512), null).asImageBitmap() }.getOrNull() }
        }
        Box(modifier, Alignment.Center) { image?.let { Image(it, null, Modifier.fillMaxSize()) } ?: Text("♪") }
    }

    @Composable
    fun SongRow(s: Song, active: Boolean, click: () -> Unit, actions: @Composable () -> Unit) {
        Row(Modifier.fillMaxWidth().clickable(onClick = click).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Art(s.id, Modifier.size(48.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                Text(s.artist, maxLines = 1, style = MaterialTheme.typography.bodySmall)
            }
            actions()
        }
    }

    @Composable
    fun NowPlaying(s: Song, playing: Boolean, pos: Long, dur: Long, fav: Boolean, onFav: () -> Unit, close: () -> Unit) {
        val p = player ?: return
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        var speed by remember { mutableStateOf(p.playbackParameters.speed) }
        var shuffle by remember { mutableStateOf(p.shuffleModeEnabled) }
        var repeat by remember { mutableStateOf(p.repeatMode) }
        var preset by remember { mutableStateOf(prefs.getInt("eq", 0)) }
        var bass by remember { mutableStateOf(prefs.getBoolean("bass", false)) }
        var sleep by remember { mutableStateOf(0) }
        var lrc by remember(s.id) { mutableStateOf(prefs.getString("lrc${s.id}", null)) }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
            if (u != null) {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                prefs.edit().putString("lrc${s.id}", u.toString()).apply()
                lrc = u.toString()
            }
        }
        val lines = remember(lrc) {
            val text = runCatching { contentResolver.openInputStream(Uri.parse(lrc))!!.bufferedReader().use { it.readText() } }.getOrDefault("")
            Regex("""\[(\d+):(\d+(?:\.\d+)?)](.*)""").findAll(text).map {
                val (m, sec, words) = it.destructured
                (m.toLong() * 60000 + (sec.toDouble() * 1000).toLong()) to words.trim()
            }.sortedBy { it.first }.toList()
        }
        fun time(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            TextButton(close) { Text("Close") }
            Art(s.id, Modifier.size(260.dp))
            Text(s.title, style = MaterialTheme.typography.titleLarge)
            Text("${s.artist} • ${s.album}")
            Slider(pos.toFloat().coerceIn(0f, dur.toFloat()), { p.seekTo(it.toLong()) }, valueRange = 0f..dur.toFloat().coerceAtLeast(1f))
            Text("${time(pos)} / ${time(dur)}")
            Row {
                TextButton({ p.seekToPrevious() }) { Text("Previous") }
                Button({ if (p.isPlaying) p.pause() else p.play() }) { Text(if (playing) "Pause" else "Play") }
                TextButton({ p.seekToNext() }) { Text("Next") }
            }
            Row {
                TextButton({ shuffle = !shuffle; p.shuffleModeEnabled = shuffle }) { Text(if (shuffle) "Shuffle on" else "Shuffle off") }
                TextButton({ repeat = (repeat + 1) % 3; p.repeatMode = repeat }) {
                    Text(when (repeat) { Player.REPEAT_MODE_ONE -> "Repeat one"; Player.REPEAT_MODE_ALL -> "Repeat all"; else -> "Repeat off" })
                }
                TextButton(onFav) { Text(if (fav) "♥" else "♡") }
            }
            TextButton({ speed = if (speed >= 2f) 0.5f else speed + 0.25f; p.setPlaybackSpeed(speed) }) { Text("Speed ${speed}x") }
            PlayerService.instance?.let { service ->
                val names = service.presets
                TextButton({ preset = (preset + 1) % names.size; service.preset(preset); prefs.edit().putInt("eq", preset).apply() }) {
                    Text("Equalizer: ${names.getOrElse(preset) { "Off" }}")
                }
                TextButton({ bass = !bass; service.bassBoost(bass); prefs.edit().putBoolean("bass", bass).apply() }) { Text(if (bass) "Bass boost on" else "Bass boost off") }
                TextButton({ sleep = if (sleep >= 60) 0 else sleep + 15; service.sleep(sleep) }) { Text(if (sleep == 0) "Sleep timer off" else "Sleep in $sleep min") }
                LaunchedEffect(Unit) { service.preset(preset); service.bassBoost(bass) }
            }
            TextButton({ pick.launch(arrayOf("*/*")) }) { Text("Choose .lrc lyrics file") }
            val now = lines.indexOfLast { it.first <= pos }
            for (i in maxOf(0, now - 2)..minOf(lines.lastIndex, maxOf(now, 0) + 3)) {
                Text(lines[i].second, color = if (i == now) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}
