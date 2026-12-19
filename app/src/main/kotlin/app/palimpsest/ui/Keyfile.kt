package app.palimpsest.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.palimpsest.R
import app.palimpsest.ffi.keyfileDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/**
 * A key file picked for one form: its name, to show, and its digest (spec §3.1). The file
 * itself is neither kept nor remembered: it is picked again at every unlock.
 */
class Keyfile(val name: String, val digest: ByteArray)

object Keyfiles {
    /** Only the first MiB of a key file counts (the core cuts there too). */
    private const val HEAD = 1024 * 1024

    /** Bytes in a key file made by the app: random, far more than a password holds. */
    private const val NEW_SIZE = 64

    fun read(context: Context, uri: Uri): Keyfile {
        val head = ByteArray(HEAD)
        var n = 0
        (context.contentResolver.openInputStream(uri) ?: error("cannot read")).use { input ->
            while (n < HEAD) {
                val k = input.read(head, n, HEAD - n)
                if (k < 0) break
                n += k
            }
        }
        val bytes = if (n == HEAD) head else head.copyOf(n)
        try {
            return Keyfile(name(context, uri), keyfileDigest(bytes))
        } finally {
            bytes.fill(0)
            head.fill(0)
        }
    }

    /** Writes a new random key file to [uri] (picked with "create document"). */
    fun create(context: Context, uri: Uri): Keyfile {
        val bytes = ByteArray(NEW_SIZE).also(SecureRandom()::nextBytes)
        try {
            (context.contentResolver.openOutputStream(uri, "wt") ?: error("cannot write")).use { it.write(bytes) }
            return Keyfile(name(context, uri), keyfileDigest(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    private fun name(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty()
}

/**
 * An optional key file under a password field: a button to pick one (and, with [canCreate],
 * to make a new one), or the picked file with a way to drop it. [onBusy] tells the form while
 * a picked file is still being read: it must not submit then, or the password would go out
 * without the file. A file that cannot be read leaves no file picked, with an error shown.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeyfileRow(
    keyfile: Keyfile?,
    onChange: (Keyfile?) -> Unit,
    canCreate: Boolean = false,
    enabled: Boolean = true,
    onBusy: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun load(block: () -> Keyfile) {
        busy = true
        onBusy(true)
        failed = false
        scope.launch {
            val k = withContext(Dispatchers.IO) { runCatching(block).getOrNull() }
            busy = false
            if (k == null) {
                failed = true
                onChange(null)
            } else {
                onChange(k)
            }
            onBusy(false)
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { load { Keyfiles.read(context, it) } }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { load { Keyfiles.create(context, it) } }
    }
    Column(Modifier.fillMaxWidth()) {
        when {
            busy -> Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            keyfile != null -> Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(KeyIcon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.keyfile_chosen, keyfile.name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onChange(null) }, enabled = enabled) {
                        Icon(Icons.Filled.Close, stringResource(R.string.keyfile_remove))
                    }
                }
            }
            else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = enabled) {
                    Icon(KeyIcon, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.keyfile_add))
                }
                if (canCreate) {
                    TextButton(onClick = { create.launch("keyfile") }, enabled = enabled) { Text(stringResource(R.string.keyfile_new)) }
                }
            }
        }
        if (failed) {
            Text(stringResource(R.string.keyfile_unreadable), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}
