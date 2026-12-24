package com.ezhou.adbconnect.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner

private const val MASK = "••••••••••••••••"

internal fun tokenText(token: String, revealed: Boolean): String = if (revealed) token else MASK

internal class TokenReveal : DefaultLifecycleObserver {
    var revealed by mutableStateOf(false)
        private set

    fun toggle() {
        revealed = !revealed
    }

    override fun onPause(owner: LifecycleOwner) {
        revealed = false
    }
}

@Composable
internal fun TokenSection(token: String) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reveal = remember { TokenReveal() }
    DisposableEffect(lifecycle) {
        lifecycle.addObserver(reveal)
        onDispose { lifecycle.removeObserver(reveal) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Auth token (read by the LAN script, never type this by hand)", style = MaterialTheme.typography.labelLarge)
        SelectableMono(tokenText(token, reveal.revealed))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = reveal::toggle) { Text(if (reveal.revealed) "Hide" else "Show") }
            TextButton(onClick = { copyWithoutPreview(context, token) }) { Text("Copy") }
        }
    }
}

/** Android 13 and later show copied text in an on-screen preview unless the clip is marked sensitive.
 * Earlier versions ignore the flag. */
@SuppressLint("InlinedApi")
private fun copyWithoutPreview(context: Context, token: String) {
    val clip = ClipData.newPlainText("adbconnect auth token", token)
    clip.description.extras = PersistableBundle().apply {
        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
