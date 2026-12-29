package com.example.mamusique

import android.content.Context
import android.provider.OpenableColumns
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest

data class Song(
    val id: Long, val path: String, val title: String, val artist: String,
    val album: String, val link: String, val played: Long = 0
)

class Player(private val context: Context) {
    private val prefs = context.getSharedPreferences("ma-musique", Context.MODE_PRIVATE)
    private var media: MediaPlayer? = null
    private val session = MediaSession(context, "MaMusique")

    val songs = mutableStateListOf<Song>()
    var queue by mutableStateOf(listOf<Song>())
    var index by mutableIntStateOf(0)
    var playing by mutableStateOf(false)
    var shuffle by mutableStateOf(false)
    var repeat by mutableIntStateOf(0) // 0 : non, 1 : liste, 2 : morceau

    val current get() = queue.getOrNull(index)
    val progress: Float
        get() = media?.let { it.currentPosition.toFloat() / it.duration.coerceAtLeast(1) } ?: 0f

    init {
        val a = JSONArray(prefs.getString("songs", "[]"))
        for (i in 0 until a.length()) a.getJSONObject(i).run {
            songs.add(Song(getLong("id"), getString("path"), getString("title"),
                getString("artist"), getString("album"), getString("link"), getLong("played")))
        }
        // Boutons Bluetooth et casque
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = toggle()
            override fun onPause() = toggle()
            override fun onSkipToNext() = step(1)
            override fun onSkipToPrevious() = step(-1)
        })
        session.isActive = true
    }

    private fun persist() {
        val a = JSONArray()
        songs.forEach {
            a.put(JSONObject().put("id", it.id).put("path", it.path).put("title", it.title)
                .put("artist", it.artist).put("album", it.album).put("link", it.link)
                .put("played", it.played))
        }
        prefs.edit().putString("songs", a.toString()).apply()
    }

    // Copie le MP3 dans l'appli pour l'écouter hors ligne
    fun add(uri: Uri, title: String, artist: String, album: String, link: String) {
        val id = System.currentTimeMillis()
        val file = File(context.filesDir, "$id.audio")
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        } ?: return
        register(id, file, title, artist, album, link)
    }

    private fun register(id: Long, file: File, title: String, artist: String, album: String, link: String) {
        songs.add(Song(id, file.path, title.ifBlank { "Sans titre" },
            artist.ifBlank { "Artiste inconnu" }, album.ifBlank { "Album inconnu" }, link))
        persist()
    }

    // Importe un fichier en prenant son nom « Artiste - Titre » (format du script)
    fun importFile(uri: Uri) {
        var name = "Sans titre"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) name = it.getString(0).substringBeforeLast('.') }
        val artist = name.substringBefore(" - ", "")
        add(uri, name.substringAfter(" - "), artist, "", "")
    }

    // Lien (YouTube, Audiomack...) ou texte « artiste titre » cherché sur YouTube
    suspend fun download(input: String) {
        val id = System.currentTimeMillis()
        val folder = File(context.cacheDir, "dl-$id")
        val target = if (input.startsWith("https://")) input else "ytsearch1:$input"
        try {
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(context)
                FFmpeg.getInstance().init(context)
                // YouTube change souvent : on tente de mettre yt-dlp à jour
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(context) }
                folder.mkdirs()
                val request = YoutubeDLRequest(target)
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
                request.addOption("--audio-quality", "0")
                request.addOption("--no-playlist")
                request.addOption("--embed-metadata")
                request.addOption("-o", folder.path + "/%(artist,uploader)s - %(title)s.%(ext)s")
                YoutubeDL.getInstance().execute(request)
            }
            val files = folder.listFiles { f -> f.extension == "mp3" }.orEmpty()
            check(files.isNotEmpty())
            files.forEachIndexed { i, source ->
                val file = File(context.filesDir, "${id + i}.audio")
                source.copyTo(file)
                val name = source.nameWithoutExtension
                register(id + i, file, name.substringAfter(" - "),
                    name.substringBefore(" - ", ""), "", input)
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    fun update(song: Song) {
        val i = songs.indexOfFirst { it.id == song.id }
        if (i >= 0) songs[i] = song
        queue = queue.map { if (it.id == song.id) song else it }
        persist()
    }

    fun delete(song: Song) {
        val now = current
        if (now?.id == song.id) {
            media?.release(); media = null
            queue = emptyList(); index = 0; updateState(false)
        } else {
            queue = queue.filter { it.id != song.id }
            index = queue.indexOfFirst { it.id == now?.id }.coerceAtLeast(0)
        }
        songs.removeAll { it.id == song.id }
        File(song.path).delete()
        persist()
    }

    fun play(list: List<Song>, song: Song) {
        queue = if (shuffle) listOf(song) + (list - song).shuffled() else list
        index = queue.indexOf(song)
        load()
    }

    fun load() {
        val song = current ?: return
        media?.release()
        media = null
        try {
            media = MediaPlayer().apply {
                setDataSource(song.path)
                prepare()
                setOnCompletionListener { ended() }
                start()
            }
            updateState(true)
            update(song.copy(played = System.currentTimeMillis()))
        } catch (e: Exception) {
            updateState(false)
        }
    }

    fun toggle() {
        val m = media
        if (m == null) {
            songs.firstOrNull()?.let { play(songs.toList(), it) }
            return
        }
        if (m.isPlaying) m.pause() else m.start()
        updateState(m.isPlaying)
    }

    fun step(n: Int) {
        if (queue.isEmpty()) return
        if (n < 0 && (media?.currentPosition ?: 0) > 3000) { media?.seekTo(0); return }
        index = (index + n + queue.size) % queue.size
        load()
    }

    private fun ended() {
        when {
            repeat == 2 -> media?.start()
            index < queue.lastIndex || repeat == 1 -> step(1)
            else -> updateState(false)
        }
    }

    fun seek(f: Float) { media?.let { it.seekTo((f * it.duration).toInt()) } }

    private fun updateState(value: Boolean) {
        playing = value
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS
        session.setPlaybackState(PlaybackState.Builder().setActions(actions).setState(
            if (value) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            (media?.currentPosition ?: 0).toLong(), 1f).build())
    }

    fun release() { media?.release(); session.release() }
}

class MainActivity : ComponentActivity() {
    private lateinit var player: Player
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = Player(applicationContext)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFFA7A0FF), background = Color(0xFF0F0F10),
                surface = Color(0xFF1A1A1C), onBackground = Color(0xFFF2F2F3))) {
                App(player)
            }
        }
    }
    override fun onDestroy() { player.release(); super.onDestroy() }
}

@Composable
fun App(p: Player) {
    var tab by remember { mutableIntStateOf(0) }
    var edit by remember { mutableStateOf<Song?>(null) }
    Scaffold(bottomBar = {
        Column {
            MiniPlayer(p)
            NavigationBar {
                listOf("⌂" to "Accueil", "＋" to "Ajouter", "♫" to "Bibliothèque")
                    .forEachIndexed { i, (icon, label) ->
                        NavigationBarItem(selected = tab == i, onClick = { tab = i },
                            icon = { Text(icon, fontSize = 20.sp) }, label = { Text(label) })
                    }
            }
        }
    }) { padding ->
        Box(Modifier.padding(padding).padding(horizontal = 16.dp).fillMaxSize()) {
            when (tab) {
                0 -> Home(p) { edit = it }
                1 -> Add(p) { tab = 2 }
                else -> Library(p) { edit = it }
            }
        }
    }
    edit?.let { EditDialog(p, it) { edit = null } }
}

@Composable
fun Title(text: String) =
    Text(text, color = MaterialTheme.colorScheme.primary, fontSize = 24.sp,
        modifier = Modifier.padding(vertical = 12.dp))

@Composable
fun SongRow(p: Player, song: Song, list: List<Song>, onEdit: (Song) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable { p.play(list, song) }.padding(vertical = 10.dp)) {
            Text(song.title)
            Text("${song.artist} · ${song.album}", fontSize = 12.sp, color = Color.Gray)
        }
        TextButton(onClick = { if (p.queue.isEmpty()) p.play(list, song) else p.queue += song }) { Text("＋") }
        TextButton(onClick = { onEdit(song) }) { Text("⋯") }
    }
}

@Composable
fun Home(p: Player, onEdit: (Song) -> Unit) {
    val recent = p.songs.filter { it.played > 0 }.sortedByDescending { it.played }.take(5)
    LazyColumn {
        item { Title("Accueil") }
        if (recent.isNotEmpty()) {
            item { Text("Vos dernières écoutes") }
            items(recent) { SongRow(p, it, recent, onEdit) }
        }
        item { Text("Vos morceaux") }
        items(p.songs) { SongRow(p, it, p.songs.toList(), onEdit) }
    }
}

@Composable
fun Library(p: Player, onEdit: (Song) -> Unit) {
    var mode by remember { mutableIntStateOf(0) }
    val groups = p.songs.groupBy {
        when (mode) { 1 -> it.artist; 2 -> it.album; else -> "" }
    }.toSortedMap()
    LazyColumn {
        item { Title("Bibliothèque") }
        item {
            Row {
                listOf("Morceaux", "Artistes", "Albums").forEachIndexed { i, name ->
                    FilterChip(selected = mode == i, onClick = { mode = i }, label = { Text(name) },
                        modifier = Modifier.padding(end = 8.dp))
                }
            }
        }
        groups.forEach { (name, list) ->
            if (name.isNotEmpty()) item { Title(name) }
            items(list) { SongRow(p, it, list, onEdit) }
        }
    }
}

@Composable
fun Field(label: String, value: String, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, label = { Text(label) }, modifier = Modifier.fillMaxWidth())

@Composable
fun Add(p: Player, done: () -> Unit) {
    var link by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var artist by remember { mutableStateOf("") }
    var album by remember { mutableStateOf("") }
    var uri by remember { mutableStateOf<Uri?>(null) }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri = it }
    val scope = rememberCoroutineScope()
    var direct by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun toast(text: String) = android.widget.Toast.makeText(context, text, 1).show()
    val many = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        var failed = 0
        uris.forEach { try { p.importFile(it) } catch (e: Exception) { failed++ } }
        if (failed > 0) toast("$failed fichier(s) illisible(s)")
        if (uris.size > failed) done()
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Title("Ajouter")
        Button(onClick = { many.launch(arrayOf("audio/*")) }) { Text("Importer plusieurs MP3") }
        Field("Lien, ou artiste et titre", direct) { direct = it }
        Button(enabled = !busy && direct.isNotBlank(), onClick = {
            busy = true
            scope.launch {
                try {
                    if ("spotify.com" in direct) {
                        toast("Spotify : tape plutôt l'artiste et le titre")
                        return@launch
                    }
                    p.download(direct.trim())
                    done()
                } catch (e: Exception) {
                    toast("Téléchargement impossible")
                } finally {
                    busy = false
                }
            }
        }) { Text(if (busy) "Téléchargement…" else "Télécharger") }
        Title("Ajouter depuis YouTube")
        Field("Lien YouTube (référence)", link) { link = it }
        Button(onClick = { picker.launch(arrayOf("audio/*")) }) {
            Text(if (uri == null) "Choisir un MP3" else "MP3 choisi ✓")
        }
        Field("Titre", title) { title = it }
        Field("Artiste", artist) { artist = it }
        Field("Album", album) { album = it }
        Button(enabled = uri != null, onClick = {
            try {
                p.add(uri!!, title.trim(), artist.trim(), album.trim(), link.trim())
                done()
            } catch (e: Exception) {
                android.widget.Toast.makeText(context, "Fichier illisible", 1).show()
            }
        }) { Text("Enregistrer") }
    }
}

@Composable
fun EditDialog(p: Player, song: Song, close: () -> Unit) {
    var title by remember { mutableStateOf(song.title) }
    var artist by remember { mutableStateOf(song.artist) }
    var album by remember { mutableStateOf(song.album) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Modifier") },
        text = {
            Column {
                Field("Titre", title) { title = it }
                Field("Artiste", artist) { artist = it }
                Field("Album", album) { album = it }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                p.update(song.copy(title = title, artist = artist, album = album)); close()
            }) { Text("Enregistrer") }
        },
        dismissButton = {
            TextButton(onClick = { p.delete(song); close() }) { Text("Supprimer") }
        }
    )
}

@Composable
fun MiniPlayer(p: Player) {
    var position by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(p.current?.id, p.playing) {
        do { position = p.progress; delay(500) } while (p.playing)
    }
    Surface {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            p.current?.let { Text("${it.title} · ${it.artist}", maxLines = 1) }
            Slider(position, { position = it; p.seek(it) }, Modifier.padding(horizontal = 16.dp))
            Row {
                TextButton(onClick = { p.shuffle = !p.shuffle }) { Text(if (p.shuffle) "⇄ ✓" else "⇄") }
                TextButton(onClick = { p.step(-1) }) { Text("⏮") }
                TextButton(onClick = { p.toggle() }) { Text(if (p.playing) "❚❚" else "▶") }
                TextButton(onClick = { p.step(1) }) { Text("⏭") }
                TextButton(onClick = { p.repeat = (p.repeat + 1) % 3 }) {
                    Text(listOf("↻", "↻ ✓", "↻¹")[p.repeat])
                }
            }
        }
    }
}
