package com.f0uri.sukunai

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

val Bg = Color(0xFF121224)
val Card = Color(0xFF1E1E3A)
val Card2 = Color(0xFF20203C)
val Muted = Color(0xFFA5A8C8)
val Accent = Color(0xFFA78BFA)
val Grad = Brush.horizontalGradient(listOf(Color(0xFF2540C8), Color(0xFF9250F0)))

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Card, onBackground = Color.White, onSurface = Color.White)) {
                Surface(Modifier.fillMaxSize(), color = Bg) { App() }
            }
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (confirm != null) context.startActivity(confirm)
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "Updated", Toast.LENGTH_LONG).show()
        }
    }
}

data class GalleryItem(val file: File, val label: String)
data class UpdateInfo(val version: String, val versionCode: Int, val apkUrl: String, val changelog: String)

fun imagesDir(ctx: Context): File = File(ctx.filesDir, "images").apply { mkdirs() }
fun loadGallery(ctx: Context): List<GalleryItem> =
    (imagesDir(ctx).listFiles { f -> f.extension == "jpg" } ?: emptyArray())
        .sortedByDescending { it.lastModified() }
        .map { f -> GalleryItem(f, File(f.parentFile, f.nameWithoutExtension + ".txt").takeIf { it.exists() }?.readText()?.take(28) ?: "Image") }

suspend fun generateImage(ctx: Context, prompt: String, style: String, w: Int, h: Int): File = withContext(Dispatchers.IO) {
    val full = when (style) {
        "Anime" -> "$prompt, anime style, vibrant, detailed"
        "Cinematic" -> "$prompt, cinematic lighting, film still, detailed"
        "3D" -> "$prompt, 3d render, octane render, detailed"
        else -> "$prompt, photorealistic, ultra detailed"
    }
    val seed = System.currentTimeMillis() % 1000000
    val key = ctx.getSharedPreferences("sukunai", Context.MODE_PRIVATE).getString("api_key", "") ?: ""
    val token = if (key.isNotBlank()) "&token=" + URLEncoder.encode(key, "UTF-8") else ""
    val url = "https://image.pollinations.ai/prompt/" + URLEncoder.encode(full, "UTF-8") +
        "?width=$w&height=$h&seed=$seed&nologo=true$token"
    val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    client.newCall(Request.Builder().url(url).header("User-Agent", "SukunAI/1.0").build()).execute().use { resp ->
        if (!resp.isSuccessful) throw IllegalStateException("http ${resp.code}")
        val bytes = resp.body?.bytes() ?: throw IllegalStateException("empty")
        if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) throw IllegalStateException("not image")
        val name = "img_$seed"
        val file = File(imagesDir(ctx), "$name.jpg")
        file.writeBytes(bytes)
        File(imagesDir(ctx), "$name.txt").writeText(prompt)
        file
    }
}

suspend fun checkUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
    try {
        val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        val req = Request.Builder().url("https://raw.githubusercontent.com/f0uri/sukun-ai/main/version.json").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val j = JSONObject(resp.body?.string() ?: return@withContext null)
            val info = UpdateInfo(j.optString("version"), j.optInt("versionCode"), j.optString("apkUrl"), j.optString("changelog"))
            if (info.versionCode > BuildConfig.VERSION_CODE && info.apkUrl.isNotBlank()) info else null
        }
    } catch (e: Exception) { null }
}

suspend fun downloadAndInstall(ctx: Context, info: UpdateInfo, onProgress: (Int) -> Unit) = withContext(Dispatchers.IO) {
    val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    val apk = File(ctx.cacheDir, "update.apk")
    client.newCall(Request.Builder().url(info.apkUrl).build()).execute().use { resp ->
        if (!resp.isSuccessful) throw IllegalStateException("http ${resp.code}")
        val body = resp.body ?: throw IllegalStateException("empty")
        val total = body.contentLength()
        var done = 0L
        body.byteStream().use { input ->
            apk.outputStream().use { out ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) withContext(Dispatchers.Main) { onProgress((done * 100 / total).toInt()) }
                }
            }
        }
    }
    val installer = ctx.packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
    params.setAppPackageName(ctx.packageName)
    if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
    val sessionId = installer.createSession(params)
    installer.openSession(sessionId).use { session ->
        apk.inputStream().use { input ->
            session.openWrite("apk", 0, apk.length()).use { out -> input.copyTo(out); session.fsync(out) }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(ctx, sessionId, Intent(ctx, InstallReceiver::class.java), flags)
        session.commit(pi.intentSender)
    }
}

fun saveToGallery(ctx: Context, file: File): Boolean {
    return try {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SukunAI")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        true
    } catch (e: Exception) { false }
}

fun shareImage(ctx: Context, file: File) {
    val uri: Uri = FileProvider.getUriForFile(ctx, "com.f0uri.sukunai.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(intent, "Share image"))
}

@Composable
fun Chip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(26.dp)).then(if (selected) Modifier.background(Grad) else Modifier.background(Card2))
        .clickable { onClick() }.padding(vertical = 13.dp), contentAlignment = Alignment.Center) {
        Text(text, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
    }
}

@Composable
fun GradButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(30.dp))
        .background(if (enabled) Grad else Brush.horizontalGradient(listOf(Color(0xFF333355), Color(0xFF333355))))
        .clickable(enabled = enabled) { onClick() }.padding(vertical = 17.dp), contentAlignment = Alignment.Center) {
        Text(text, fontWeight = FontWeight.Bold, fontSize = 19.sp, color = Color.White)
    }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var prompt by remember { mutableStateOf("") }
    var style by remember { mutableStateOf("Cinematic") }
    var size by remember { mutableStateOf("Square") }
    var generating by remember { mutableStateOf(false) }
    var cooldown by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<File?>(null) }
    var gallery by remember { mutableStateOf(loadGallery(ctx)) }
    var update by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateProgress by remember { mutableStateOf<Int?>(null) }
    var apiKey by remember { mutableStateOf(ctx.getSharedPreferences("sukunai", Context.MODE_PRIVATE).getString("api_key", "") ?: "") }

    LaunchedEffect(Unit) { update = checkUpdate() }
    LaunchedEffect(cooldown) { if (cooldown > 0) { delay(1000); cooldown-- } }

    fun doGenerate() {
        if (prompt.isBlank() || generating || cooldown > 0) return
        generating = true; error = ""
        val (w, h) = when (size) { "Portrait" -> 768 to 1024; "Wide" -> 1024 to 576; else -> 1024 to 1024 }
        scope.launch {
            try {
                result = generateImage(ctx, prompt.trim(), style, w, h)
                gallery = loadGallery(ctx); cooldown = 45
            } catch (e: Exception) { error = "Could not generate. Check connection and try again." }
            generating = false
        }
    }

    if (update != null && updateProgress == null) {
        AlertDialog(onDismissRequest = { update = null },
            title = { Text("Update ${update!!.version}") },
            text = { Text(update!!.changelog) },
            confirmButton = { TextButton(onClick = {
                val info = update!!; updateProgress = 0
                scope.launch {
                    try { downloadAndInstall(ctx, info) { updateProgress = it } }
                    catch (e: Exception) { Toast.makeText(ctx, "Update failed", Toast.LENGTH_LONG).show() }
                    updateProgress = null; update = null
                }
            }) { Text("Update") } },
            dismissButton = { TextButton(onClick = { update = null }) { Text("Later") } })
    }
    if (updateProgress != null) {
        AlertDialog(onDismissRequest = {}, title = { Text("Downloading update") },
            text = { Column { LinearProgressIndicator(progress = { (updateProgress ?: 0) / 100f }, Modifier.fillMaxWidth()); Spacer(Modifier.height(8.dp)); Text("${updateProgress}%") } },
            confirmButton = {})
    }

    Scaffold(containerColor = Bg, bottomBar = {
        NavigationBar(containerColor = Color(0xFF181830)) {
            listOf("✦" to "Create", "▦" to "Gallery", "⚙" to "Settings").forEachIndexed { i, (icon, label) ->
                NavigationBarItem(selected = tab == i && result == null,
                    onClick = { tab = i; result = null; if (i == 1) gallery = loadGallery(ctx) },
                    icon = { Text(icon, fontSize = 18.sp) }, label = { Text(label) },
                    colors = NavigationBarItemDefaults.colors(selectedIconColor = Accent, selectedTextColor = Accent, unselectedIconColor = Muted, unselectedTextColor = Muted, indicatorColor = Card))
            }
        }
    }) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when {
                result != null -> ResultScreen(result!!, prompt, cooldown, generating,
                    onSave = { Toast.makeText(ctx, if (saveToGallery(ctx, result!!)) "Saved" else "Save failed", Toast.LENGTH_SHORT).show() },
                    onAgain = { doGenerate() },
                    onShare = { shareImage(ctx, result!!) },
                    onNew = { result = null; tab = 0 })
                tab == 0 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(58.dp).clip(RoundedCornerShape(16.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                            Text("☾", fontSize = 34.sp, color = Color(0xFF4B2FBF), fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(14.dp))
                        Column { Text("Sukun AI", fontSize = 28.sp, fontWeight = FontWeight.Bold); Text("Create any image", color = Muted) }
                    }
                    Spacer(Modifier.height(22.dp))
                    OutlinedTextField(value = prompt, onValueChange = { prompt = it },
                        placeholder = { Text("Describe your image...", color = Muted) },
                        modifier = Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(24.dp)).background(Card),
                        shape = RoundedCornerShape(24.dp),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = Color(0xFF464673)))
                    TextButton(onClick = { if (prompt.isNotBlank() && !prompt.contains("detailed")) prompt = prompt.trim() + ", highly detailed, beautiful lighting" }) {
                        Text("✦  Enhance prompt", color = Accent, fontWeight = FontWeight.Bold)
                    }
                    Text("Style", fontWeight = FontWeight.Bold, fontSize = 17.sp); Spacer(Modifier.height(10.dp))
                    listOf("Realistic", "Anime", "Cinematic", "3D").chunked(2).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { s -> Chip(s, style == s, Modifier.weight(1f)) { style = s } }
                        }; Spacer(Modifier.height(12.dp))
                    }
                    Text("Size", fontWeight = FontWeight.Bold, fontSize = 17.sp); Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        listOf("Square", "Portrait", "Wide").forEach { s -> Chip(s, size == s, Modifier.weight(1f)) { size = s } }
                    }
                    Spacer(Modifier.height(24.dp))
                    if (generating) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = Accent); Spacer(Modifier.height(10.dp))
                            Text("Creating your image...", color = Muted)
                        }
                    } else {
                        GradButton(if (cooldown > 0) "Wait ${cooldown}s" else "✦  Generate", prompt.isNotBlank() && cooldown == 0) { doGenerate() }
                    }
                    if (error.isNotBlank()) { Spacer(Modifier.height(12.dp)); Text(error, color = Color(0xFFFF8A8A)) }
                    Spacer(Modifier.height(14.dp))
                    Text("Free  •  one image every 45 sec", color = Muted, modifier = Modifier.align(Alignment.CenterHorizontally))
                }
                tab == 1 -> Column(Modifier.fillMaxSize().padding(20.dp)) {
                    Text("My images", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Text("Saved on your phone", color = Muted); Spacer(Modifier.height(18.dp))
                    if (gallery.isEmpty()) Text("No images yet. Create your first one.", color = Muted)
                    LazyVerticalGrid(GridCells.Fixed(2), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(gallery) { item ->
                            Column(Modifier.clickable { result = item.file; prompt = item.label }) {
                                AsyncImage(model = item.file, contentDescription = item.label,
                                    modifier = Modifier.aspectRatio(1f).clip(RoundedCornerShape(22.dp)).background(Card), contentScale = ContentScale.Crop)
                                Spacer(Modifier.height(6.dp)); Text(item.label, fontSize = 14.sp, maxLines = 1)
                            }
                        }
                    }
                }
                else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                    Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(20.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Card).padding(18.dp)) {
                        Column {
                            Text("⚙  API key (optional)", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text("Works free without a key. Add a Pollinations key only if you have one.", color = Muted, fontSize = 13.sp)
                            Spacer(Modifier.height(12.dp))
                            OutlinedTextField(apiKey, { apiKey = it }, Modifier.fillMaxWidth(), placeholder = { Text("API key") }, singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = Color(0xFF464673)))
                            Spacer(Modifier.height(12.dp))
                            GradButton("Save key") {
                                ctx.getSharedPreferences("sukunai", Context.MODE_PRIVATE).edit().putString("api_key", apiKey.trim()).apply()
                                Toast.makeText(ctx, "Saved", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Card).padding(18.dp)) {
                        Column {
                            Text("OTA updates", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text("Version ${BuildConfig.VERSION_NAME}", color = Muted); Spacer(Modifier.height(12.dp))
                            GradButton("Check for update") {
                                scope.launch {
                                    val info = checkUpdate()
                                    if (info != null) update = info
                                    else Toast.makeText(ctx, "No update available", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ResultScreen(file: File, prompt: String, cooldown: Int, generating: Boolean,
                 onSave: () -> Unit, onAgain: () -> Unit, onShare: () -> Unit, onNew: () -> Unit) {
    val bitmap = remember(file.absolutePath, file.lastModified()) {
        BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Your image", fontSize = 28.sp, fontWeight = FontWeight.Bold); Text("♡", fontSize = 26.sp)
        }
        Spacer(Modifier.height(18.dp))
        if (bitmap != null) Image(bitmap, null, Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).border(1.dp, Color(0xFF464673), RoundedCornerShape(28.dp)), contentScale = ContentScale.FillWidth)
        else AsyncImage(model = file, contentDescription = null, modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(28.dp)), contentScale = ContentScale.Crop)
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Card).padding(16.dp)) {
            Text("“$prompt”", color = Color(0xFFCDD0E6))
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            listOf("↓" to "Save", "↻" to if (cooldown > 0) "${cooldown}s" else "Again", "↗" to "Share").forEachIndexed { i, (icon, label) ->
                Box(Modifier.weight(1f).clip(RoundedCornerShape(24.dp)).background(Card2)
                    .clickable(enabled = i != 1 || (cooldown == 0 && !generating)) {
                        when (i) { 0 -> onSave(); 1 -> onAgain(); else -> onShare() }
                    }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(icon, fontSize = 24.sp, fontWeight = FontWeight.Bold); Text(label, fontSize = 14.sp)
                    }
                }
            }
        }
        if (generating) { Spacer(Modifier.height(14.dp)); LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent) }
        Spacer(Modifier.height(16.dp))
        GradButton("✦  New image") { onNew() }
    }
}
