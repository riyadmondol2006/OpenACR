package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.backup.IdentityChanged
import com.riyadm.openacr.backup.OAuth
import com.riyadm.openacr.backup.Type
import com.riyadm.openacr.data.Target
import com.riyadm.openacr.util.Secrets
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun icon(t: Type) = when (t) { Type.EMAIL -> Icons.Rounded.Email; Type.FOLDER -> Icons.Rounded.Folder; Type.WEBDAV, Type.FTP, Type.SFTP -> Icons.Rounded.Dns; else -> Icons.Rounded.Cloud }

@Composable
fun BackupScreen(back: () -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val scope = LocalMainScope.current
    val snack = LocalSnack.current
    val targets by remember { Graph.db.misc().targets() }.collectAsStateWithLifecycle(emptyList())
    val progress by Graph.backups.progress.collectAsStateWithLifecycle()
    val encrypt by p.backupEncrypt.state()
    val drop by p.backupDeleteLocal.state()
    // Kept while the lock screen covers this one, for example after copying a password from another app.
    var add by rememberSaveable { mutableStateOf<Type?>(null) }
    var edit by rememberSaveable { mutableLongStateOf(0L) }
    var again by rememberSaveable { mutableLongStateOf(0L) }
    var ask by remember { mutableStateOf(false) }
    var warn by remember { mutableStateOf(false) }
    val noPicker = stringResource(R.string.t_this_phone_has_no_app_for)
    val keep = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) scope.launch {
            runCatching { ctx.contentResolver.takePersistableUriPermission(u, keep) }
            Graph.backups.save(Target(type = Type.FOLDER.id, title = Uri.decode(u.lastPathSegment.orEmpty()).substringAfterLast('/').substringAfterLast(':').ifEmpty { "Folder" }, config = ""), JSONObject().put("uri", u.toString()))
            Graph.backups.enqueue()
        }
    }
    Page(stringResource(R.string.t_backup), back) {
        progress?.let { g -> item { Group { Column(Modifier.padding(18.dp)) { Text(stringResource(R.string.t_copying_to_x, g.target), style = MaterialTheme.typography.titleMedium); LinearProgressIndicator({ if (g.total > 0) g.done.toFloat() / g.total else 0f }, Modifier.fillMaxWidth().padding(vertical = 10.dp)); TextButton({ Graph.backups.cancel() }) { Text(stringResource(R.string.t_stop)) } } } } }
        if (targets.isNotEmpty()) {
            item {
                Group(stringResource(R.string.t_your_backups)) {
                    targets.forEachIndexed { i, t ->
                        if (i > 0) Divide()
                        val n by remember(t.id) { Graph.db.misc().uploaded(t.id) }.collectAsStateWithLifecycle(0)
                        Item(t.title, t.lastError?.let { stringResource(R.string.t_problem_x, it) } ?: "${Type.of(t.type).title} · " + if (!t.enabled) stringResource(R.string.t_paused) else pluralStringResource(R.plurals.copied, n, n), icon(Type.of(t.type)), if (t.lastError != null) voices.warn else voices.good, onClick = { edit = t.id })
                    }
                }
            }
            item { Button({ Graph.backups.enqueue(now = true) }, enabled = progress == null) { Text(stringResource(R.string.t_back_up_now)) } }
        }
        item {
            Group(stringResource(R.string.t_add_a_backup)) {
                Type.entries.forEachIndexed { i, t ->
                    if (i > 0) Divide()
                    Item(t.title, when (t) { Type.FOLDER -> stringResource(R.string.t_a_memory_card_a_usb_stick); Type.EMAIL -> stringResource(R.string.t_sends_each_recording_as_an_attachment); else -> null }, icon(t), onClick = { if (t != Type.FOLDER) add = t else runCatching { folder.launch(null) }.onFailure { scope.launch { snack.showSnackbar(noPicker) } } })
                }
            }
        }
        item {
            Group(stringResource(R.string.t_how)) {
                Toggle(stringResource(R.string.t_use_mobile_data_too), stringResource(R.string.t_otherwise_only_on_wi_fi), p.backupCellular) { Graph.backups.enqueue(changed = true) }; Divide()
                Toggle(stringResource(R.string.t_file_names_start_with_the_date), null, p.backupDateFirst); Divide()
                Toggle(stringResource(R.string.t_encrypt_before_uploading), stringResource(R.string.t_only_someone_with_your_passphrase_can), encrypt) { on -> if (on) ask = true else p.backupEncrypt.value = false }; Divide()
                Toggle(stringResource(R.string.t_remove_from_phone_after_backup), stringResource(R.string.t_they_wait_in_the_trash_first), drop) { on -> if (on) warn = true else p.backupDeleteLocal.value = false }
            }
        }
    }
    add?.let { t -> TargetSheet(t, null, { add = null }) { title, c -> Graph.backups.save(Target(type = t.id, title = title, config = ""), c); add = null; Graph.backups.enqueue() } }
    targets.firstOrNull { it.id == again }?.let { t -> TargetSheet(Type.of(t.type), remember(t.id) { Graph.backups.config(t) }, { again = 0 }) { _, c -> Graph.backups.change(Graph.db.misc().target(t.id)!!, c); again = 0; Graph.backups.enqueue() } }
    targets.firstOrNull { it.id == edit }?.let { t -> EditSheet(t, { edit = 0 }, { edit = 0; again = t.id }) { m -> scope.launch { snack.showSnackbar(m) } } }
    if (ask) { var a by remember { mutableStateOf("") }; Ask(stringResource(R.string.t_passphrase), stringResource(R.string.t_write_it_down_somewhere_safe_without), stringResource(R.string.t_save), { ask = false }, enabled = a.length >= 8, extra = { OutlinedTextField(a, { a = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.t_at_least_8_characters)) }, singleLine = true) }) { p.backupPassphrase.value = Secrets.seal(a); p.backupEncrypt.value = true; ask = false } }
    if (warn) Ask(stringResource(R.string.t_remove_recordings_from_the_phone), stringResource(R.string.t_after_a_recording_is_at_every), stringResource(R.string.t_remove), { warn = false }, danger = true) { p.backupDeleteLocal.value = true; warn = false }
}

/** What was typed into a form so far, without passwords. */
private val OPEN_FIELDS = listSaver<SnapshotStateMap<String, String>, String>({ m -> m.filterKeys { it !in setOf("password", "key", "clientSecret") }.flatMap { listOf(it.key, it.value) } }) { l -> mutableStateMapOf<String, String>().apply { l.chunked(2).forEach { put(it[0], it[1]) } } }

private class Field(val key: String, val label: String, val secret: Boolean = false, val number: Boolean = false, val start: String = "", val lines: Int = 1, val hint: String? = null)

@Composable
private fun TargetSheet(t: Type, old: JSONObject?, close: () -> Unit, save: suspend (String, JSONObject) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val v = rememberSaveable(saver = OPEN_FIELDS) { mutableStateMapOf<String, String>().apply { old?.let { o -> for (k in listOf("url", "host", "port", "user", "path", "to", "clientId")) o.optString(k).ifEmpty { null }?.let { put(k, it) } } } }
    var tls by rememberSaveable { mutableStateOf(old?.optBoolean("tls", true) ?: true) }
    var busy by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var stranger by remember { mutableStateOf(false) }
    var trust by remember { mutableStateOf(false) }
    val oauth = t == Type.DRIVE || t == Type.DROPBOX || t == Type.ONEDRIVE
    val built = remember { OAuth.of(t, JSONObject())?.clientId?.isNotBlank() == true }
    val done = stringResource(R.string.t_done_you_can_go_back_to)
    val fields = when (t) {
        Type.WEBDAV -> listOf(Field("url", stringResource(R.string.t_address), hint = "https://cloud.example.org/remote.php/dav/files/me"), Field("user", stringResource(R.string.t_user_name)), Field("password", stringResource(R.string.t_password_or_app_password), secret = true))
        Type.FTP -> listOf(Field("host", stringResource(R.string.t_server)), Field("port", stringResource(R.string.t_port), number = true, start = "21"), Field("user", stringResource(R.string.t_user_name)), Field("password", stringResource(R.string.t_password), secret = true), Field("path", stringResource(R.string.t_folder_on_the_server_optional)))
        Type.SFTP -> listOf(Field("host", stringResource(R.string.t_server)), Field("port", stringResource(R.string.t_port), number = true, start = "22"), Field("user", stringResource(R.string.t_user_name)), Field("password", stringResource(R.string.t_password_or_passphrase_of_the_key), secret = true), Field("key", stringResource(R.string.t_private_key_optional), lines = 3), Field("path", stringResource(R.string.t_folder_on_the_server_optional)))
        Type.EMAIL -> listOf(Field("host", stringResource(R.string.t_outgoing_mail_server), start = "smtp.gmail.com"), Field("port", stringResource(R.string.t_port), number = true, start = "465"), Field("user", stringResource(R.string.t_email_address)), Field("password", stringResource(R.string.t_app_password), secret = true), Field("to", stringResource(R.string.t_send_to_empty_to_yourself)))
        Type.DRIVE -> if (built) emptyList() else listOf(Field("clientId", stringResource(R.string.t_client_id)), Field("clientSecret", stringResource(R.string.t_client_secret), secret = true))
        else -> if (built) emptyList() else listOf(Field("clientId", if (t == Type.DROPBOX) stringResource(R.string.t_app_key) else stringResource(R.string.t_client_id)))
    }
    ModalBottomSheet({ job?.cancel(); close() }, sheetState = rememberModalBottomSheetState(true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 0.dp, 24.dp, 24.dp).navigationBarsPadding(), Arrangement.spacedBy(12.dp)) {
            Text(t.title, style = MaterialTheme.typography.titleLarge)
            if (oauth && !built) Text(stringResource(R.string.t_this_build_has_no_sign_in, t.title, OAuth.REDIRECT), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (oauth && built) Text(stringResource(R.string.t_your_browser_opens_to_sign_in), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (t == Type.EMAIL) {
                val presets = listOf("Gmail" to "smtp.gmail.com", "Outlook" to "smtp-mail.outlook.com", "Yahoo" to "smtp.mail.yahoo.com", "AOL" to "smtp.aol.com", "Yandex" to "smtp.yandex.com", "Mail.ru" to "smtp.mail.ru", "GMX" to "mail.gmx.net", "iCloud" to "smtp.mail.me.com")
                Choose(stringResource(R.string.t_mail_service), v["host"] ?: "smtp.gmail.com", presets.map { it.second to it.first }, stringResource(R.string.t_other)) { v["host"] = it; v["port"] = if (it in setOf("smtp-mail.outlook.com", "smtp.mail.me.com")) "587" else "465" }
                Text(stringResource(R.string.t_most_services_want_an_app_password), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            for (f in fields) OutlinedTextField(v[f.key] ?: f.start, { v[f.key] = it }, Modifier.fillMaxWidth(), label = { Text(f.label) }, supportingText = f.hint?.let { { Text(it) } }, singleLine = f.lines == 1, minLines = f.lines, maxLines = f.lines.coerceAtLeast(1) + 2, visualTransformation = if (f.secret) PasswordVisualTransformation() else VisualTransformation.None, keyboardOptions = KeyboardOptions(keyboardType = if (f.number) KeyboardType.Number else if (f.secret) KeyboardType.Password else KeyboardType.Uri))
            if (t == Type.FTP) Toggle(stringResource(R.string.t_encrypted_connection_ftps), if (tls) null else stringResource(R.string.t_without_it_your_password_and_recordings), tls) { tls = it }
            if (t == Type.WEBDAV && v["url"].orEmpty().startsWith("http://", true)) Text(stringResource(R.string.t_this_address_is_not_encrypted_only), color = voices.warn, style = MaterialTheme.typography.bodyMedium)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            if (stranger) Toggle(stringResource(R.string.t_accept_the_new_identity), stringResource(R.string.t_only_if_you_set_up_the), trust) { trust = it }
            Button({
                busy = true; error = null
                job = scope.launch {
                    try {
                        val c = JSONObject()
                        // The server's remembered identity stays, so a changed password cannot be handed to an impostor.
                        old?.optString("hostKey")?.ifEmpty { null }?.let { if (!trust && v["host"]?.trim() == old.optString("host") && (v["port"] ?: "22") == old.optString("port", "22")) c.put("hostKey", it) }
                        for (f in fields) (v[f.key] ?: f.start).trim().ifEmpty { null }?.let { if (f.number) c.put(f.key, it.toInt()) else c.put(f.key, it) }
                        if (t == Type.FTP) c.put("tls", tls)
                        if (oauth) { val o = OAuth.of(t, c)!!; val got = o.signIn(done) { u -> ctx.startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; got.keys().forEach { k -> c.put(k, got.get(k)) } }
                        val final = Graph.backups.test(t, c)
                        save(when (t) { Type.WEBDAV -> Uri.parse(c.getString("url")).host ?: t.title; Type.FTP, Type.SFTP -> c.getString("host"); Type.EMAIL -> c.optString("to").ifBlank { c.getString("user") }; else -> t.title }, final)
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { stranger = e is IdentityChanged; error = e.message ?: e.javaClass.simpleName } finally { busy = false }
                }
            }, enabled = !busy) { if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(if (oauth) stringResource(R.string.t_sign_in) else stringResource(R.string.t_test_and_save)) }
        }
    }
}

@Composable
private fun EditSheet(t: Target, close: () -> Unit, again: () -> Unit, say: (String) -> Unit) {
    val scope = LocalMainScope.current
    val dao = Graph.db.misc()
    var now by remember { mutableStateOf(t) }
    val job by Graph.library.job.collectAsStateWithLifecycle()
    var remove by remember { mutableStateOf(false) }
    val res = LocalResources.current
    fun change(n: Target) { now = n; scope.launch { dao.save(n) } }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp, 0.dp, 24.dp, 24.dp).navigationBarsPadding(), Arrangement.spacedBy(12.dp)) {
            Text(t.title, style = MaterialTheme.typography.titleLarge)
            t.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Group {
                Toggle(stringResource(R.string.t_active), null, now.enabled) { change(now.copy(enabled = it)) }; Divide()
                Toggle(stringResource(R.string.t_only_starred_recordings), null, now.starredOnly) { change(now.copy(starredOnly = it)) }; Divide()
                Toggle(stringResource(R.string.t_a_folder_for_each_day), null, now.byDate) { change(now.copy(byDate = it)) }
            }
            job?.let { j -> LinearProgressIndicator({ if (j.total > 0) j.done.toFloat() / j.total else 0f }, Modifier.fillMaxWidth()) }
            if (Type.of(t.type) != Type.FOLDER) TextButton(again) { Text(stringResource(R.string.t_change_sign_in_or_address)) }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                if (Type.of(t.type) != Type.EMAIL) OutlinedButton({ Graph.library.work(say) { p -> val n = Graph.backups.restore(t, p); res.getQuantityString(R.plurals.x_recordings_restored, n, n) } }, enabled = job == null) { Text(stringResource(R.string.t_restore_recordings)) }
                TextButton({ remove = true }) { Text(stringResource(R.string.t_remove), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
    if (remove) Ask(stringResource(R.string.t_remove_this_backup), stringResource(R.string.t_the_files_that_were_already_copied), stringResource(R.string.t_remove), { remove = false }, danger = true) { scope.launch { dao.dropTarget(t.id) }; remove = false; close() }
}
