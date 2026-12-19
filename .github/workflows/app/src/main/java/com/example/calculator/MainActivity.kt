package com.example.calculator

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

// True while an external screen (photo picker, delete prompt) is open,
// so the app does not lock itself when it goes to the background.
var externalFlow = false

sealed class Screen {
    object Calc : Screen()
    object Vault : Screen()
    data class Viewer(val file: File) : Screen()
}

class MainActivity : ComponentActivity() {

    private var screen by mutableStateOf<Screen>(Screen.Calc)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Blocks screenshots, screen recording and the preview in the recent-apps list.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        setContent {
            MaterialTheme {
                BackHandler(enabled = screen !is Screen.Calc) {
                    screen = if (screen is Screen.Viewer) Screen.Vault else Screen.Calc
                }
                when (val s = screen) {
                    Screen.Calc -> CalculatorScreen(
                        isSecret = { VaultStore.isCode(this@MainActivity, it) },
                        onOpenVault = { screen = Screen.Vault }
                    )
                    Screen.Vault -> VaultScreen(
                        onOpen = { screen = Screen.Viewer(it) },
                        onLock = { screen = Screen.Calc }
                    )
                    is Screen.Viewer -> ViewerScreen(s.file) { screen = Screen.Vault }
                }
            }
        }
    }

    // Leaving the app brings you back to the plain calculator.
    override fun onStop() {
        super.onStop()
        if (!externalFlow) screen = Screen.Calc
    }
}

// ---------------------------------------------------------------------------
// Storage helpers
// ---------------------------------------------------------------------------

object VaultStore {
    private const val PREFS = "vault_prefs"
    private const val KEY = "code_hash"
    private const val DEFAULT_CODE = "1234"

    private fun sha(s: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun isCode(ctx: Context, input: String): Boolean {
        val stored = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: sha(DEFAULT_CODE)
        return sha(input) == stored
    }

    fun setCode(ctx: Context, code: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, sha(code)).apply()
    }

    private fun dir(ctx: Context): File = File(ctx.filesDir, "vault").apply { mkdirs() }

    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun isVideo(f: File): Boolean =
        f.extension.lowercase() in setOf("mp4", "3gp", "webm", "mkv", "mov")

    fun importUri(ctx: Context, uri: android.net.Uri): Boolean {
        val mime = ctx.contentResolver.getType(uri)
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: if (mime?.startsWith("video") == true) "mp4" else "jpg"
        val out = File(dir(ctx), "${UUID.randomUUID()}.$ext")
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out.exists() && out.length() > 0
        } catch (e: Exception) {
            out.delete()
            false
        }
    }

    // Moves a file back to the gallery (Pictures/Restored or Movies/Restored).
    fun restore(ctx: Context, f: File): Boolean {
        val video = isVideo(f)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase())
            ?: if (video) "video/mp4" else "image/jpeg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                if (video) "Movies/Restored" else "Pictures/Restored"
            )
        }
        val collection =
            if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = ctx.contentResolver.insert(collection, values) ?: return false
        return try {
            ctx.contentResolver.openOutputStream(uri)?.use { output ->
                f.inputStream().use { it.copyTo(output) }
            }
            f.delete()
            true
        } catch (e: Exception) {
            false
        }
    }
}

fun loadBitmap(f: File, maxSize: Int): Bitmap? = try {
    if (VaultStore.isVideo(f)) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            r.getFrameAtTime(0)
        } finally {
            r.release()
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxSize || bounds.outHeight / sample > maxSize) sample *= 2
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
} catch (e: Exception) {
    null
}

// ---------------------------------------------------------------------------
// Vault screens
// ---------------------------------------------------------------------------

@Composable
fun VaultScreen(onOpen: (File) -> Unit, onLock: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableStateOf(0) }
    val files = remember(refresh) { VaultStore.list(ctx) }
    var showCodeDialog by remember { mutableStateOf(false) }

    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { externalFlow = false }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        externalFlow = false
        if (uris.isNotEmpty()) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    uris.count { VaultStore.importUri(ctx, it) }
                }
                refresh++
                Toast.makeText(ctx, "$ok file(s) hidden", Toast.LENGTH_SHORT).show()
                // Ask Android to delete the originals from the gallery.
                try {
                    externalFlow = true
                    val request = MediaStore.createDeleteRequest(ctx.contentResolver, uris)
                    deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                } catch (e: Exception) {
                    externalFlow = false
                    Toast.makeText(
                        ctx,
                        "Please delete the originals from your gallery yourself",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF121212))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Vault", color = Color.White, fontSize = 24.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { showCodeDialog = true }) { Text("Change code") }
            TextButton(onClick = onLock) { Text("Lock") }
        }

        Button(
            onClick = {
                externalFlow = true
                picker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
        ) { Text("+ Hide photos / videos") }

        if (files.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Nothing hidden yet", color = Color.Gray)
            }
        } else {
            LazyVerticalGrid(columns = GridCells.Fixed(3)) {
                items(files, key = { it.name }) { f ->
                    Thumb(
                        file = f,
                        modifier = Modifier
                            .padding(2.dp)
                            .aspectRatio(1f)
                            .clickable { onOpen(f) }
                    )
                }
            }
        }
    }

    if (showCodeDialog) {
        var newCode by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCodeDialog = false },
            title = { Text("New secret code") },
            text = {
                OutlinedTextField(
                    value = newCode,
                    onValueChange = { v -> if (v.all { it.isDigit() }) newCode = v },
                    label = { Text("At least 4 digits") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (newCode.length >= 4) {
                        VaultStore.setCode(ctx, newCode)
                        showCodeDialog = false
                        Toast.makeText(ctx, "Code changed", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(ctx, "Use at least 4
