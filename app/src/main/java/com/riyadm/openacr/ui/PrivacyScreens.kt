package com.riyadm.openacr.ui

import androidx.compose.ui.res.stringResource
import android.Manifest
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R
import com.riyadm.openacr.util.Secrets
import com.riyadm.openacr.widget.HomeWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun biometricReady(ctx: android.content.Context) = BiometricManager.from(ctx).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

@Composable
fun LockScreen() {
    val p = Graph.prefs
    val act = LocalActivity.current as FragmentActivity
    val scope = rememberCoroutineScope()
    val tick = LocalHapticFeedback.current
    var typed by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var wait by remember { mutableLongStateOf(0L) }
    val finger = p.biometric.value && biometricReady(act)
    val title = stringResource(R.string.t_unlock_openacr)
    val usePin = stringResource(R.string.t_use_pin)
    fun open() { p.pinFails.value = 0; p.pinLockedUntil.value = 0; Lock.open.value = true }
    fun ask() = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() { override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) = open() })
        .authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title).setNegativeButtonText(usePin).setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK).build())
    LaunchedEffect(Unit) { if (finger) ask() }
    LaunchedEffect(Unit) { while (true) { wait = (p.pinLockedUntil.value - System.currentTimeMillis()).coerceIn(0, 3_600_000); delay(500) } }

    fun key(c: Char) {
        if (busy || wait > 0 || typed.length >= 12) return
        tick.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        wrong = false
        typed += c
        // An attempt counts once all digits are in.
        if (typed.length < PinLength.of()) return
        val now = typed
        busy = true
        scope.launch {
            val good = withContext(Dispatchers.Default) { Secrets.checkPin(now, p.pin.value.substringAfter('#')) }
            busy = false
            if (good) open()
            else {
                typed = ""; wrong = true
                val f = p.pinFails.value + 1
                p.pinFails.value = f
                // The pause doubles with every wrong try, so guessing is hopeless.
                if (f >= 5) p.pinLockedUntil.value = System.currentTimeMillis() + (30_000L shl (f - 5).coerceAtMost(6))
            }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Image(painterResource(R.drawable.logo), null, Modifier.size(72.dp))
        Spacer(Modifier.height(16.dp))
        Text(if (wait > 0) stringResource(R.string.t_too_many_tries_wait_x, duration(wait)) else if (wrong) stringResource(R.string.t_that_is_not_the_pin) else stringResource(R.string.t_enter_your_pin), style = MaterialTheme.typography.titleMedium, color = if (wrong || wait > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(20.dp))
        Row(Modifier.height(16.dp), Arrangement.spacedBy(12.dp)) { repeat(PinLength.of()) { Box(Modifier.size(14.dp).background(if (it < typed.length) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)) } }
        Spacer(Modifier.height(28.dp))
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { for (row in listOf("123", "456", "789", "f0b")) Row(Modifier.padding(vertical = 7.dp), Arrangement.spacedBy(20.dp)) {
            for (c in row) when (c) {
                'f' -> Key(if (finger) ({ ask() }) else null) { if (finger) Icon(Icons.Rounded.Fingerprint, stringResource(R.string.t_use_fingerprint_or_face)) }
                'b' -> Key({ typed = typed.dropLast(1) }) { Icon(Icons.AutoMirrored.Rounded.Backspace, stringResource(R.string.t_delete_digit)) }
                else -> Key({ key(c) }, true) { Text("$c", style = MaterialTheme.typography.headlineSmall) }
            }
        } }
    }
}

/** How many digits the PIN has, kept so the lock screen knows when an attempt is complete. */
private object PinLength { fun of() = Graph.prefs.pin.value.substringBefore('#', "4").toIntOrNull() ?: 4 }

@Composable
private fun Key(click: (() -> Unit)?, filled: Boolean = false, content: @Composable () -> Unit) = Box(
    Modifier.size(74.dp).clip(CircleShape).background(if (filled) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.background).let { if (click != null) it.clickable(onClick = click) else it }, Alignment.Center,
) { content() }

@Composable
fun PrivacySettings(back: () -> Unit) {
    val p = Graph.prefs
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pin by p.pin.state()
    val after by p.lockAfter.state()
    val geo by p.geotag.state()
    var set by remember { mutableStateOf(false) }
    val background = rememberPermission()
    val ask = rememberPermission { if (Graph.geo.allowed) { p.geotag.value = true; if (Build.VERSION.SDK_INT >= 29) background(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) } }
    val snack = LocalSnack.current
    val main = LocalMainScope.current
    val res = LocalResources.current
    Page(stringResource(R.string.t_privacy_and_lock), back) {
        item {
            Group(stringResource(R.string.t_lock)) {
                Toggle(stringResource(R.string.t_lock_openacr_with_a_pin), stringResource(R.string.t_also_hides_it_from_screenshots_and), pin.isNotEmpty()) { on -> if (on) set = true else { p.pin.value = ""; p.pinFails.value = 0; HomeWidget.refresh(ctx) } }
                if (pin.isNotEmpty()) {
                    Divide(); Item(stringResource(R.string.t_change_pin), null, onClick = { set = true })
                    if (biometricReady(ctx)) { Divide(); Toggle(stringResource(R.string.t_fingerprint_or_face), null, p.biometric) }
                    Divide(); Choose(stringResource(R.string.t_lock), after, listOf(0 to stringResource(R.string.t_at_once), 60 to stringResource(R.string.t_after_1_minute), 300 to stringResource(R.string.t_after_5_minutes), 900 to stringResource(R.string.t_after_15_minutes))) { p.lockAfter.value = it }
                }
            }
        }
        if (pin.isNotEmpty()) item { Text(stringResource(R.string.t_if_you_forget_the_pin_clear), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item {
            Group(stringResource(R.string.t_place)) {
                Toggle(stringResource(R.string.t_remember_where_calls_took_place), stringResource(R.string.t_kept_only_on_this_phone), geo) { on -> if (!on) p.geotag.value = false else if (Graph.geo.allowed) p.geotag.value = true else ask(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) }
                if (geo) {
                    Divide(); Toggle(stringResource(R.string.t_save_power), stringResource(R.string.t_use_the_last_known_place_instead), p.geoPassive)
                    Divide(); Item(stringResource(R.string.t_look_up_addresses_again), stringResource(R.string.t_for_example_after_changing_the_phones), onClick = { Graph.library.work({ m -> main.launch { snack.showSnackbar(m) } }) { val n = Graph.geo.refreshAll(); res.getQuantityString(R.plurals.x_addresses_updated, n, n) } })
                }
            }
        }
    }
    if (set) {
        var a by remember { mutableStateOf("") }
        var b by remember { mutableStateOf("") }
        val ok = a.length in 4..12 && a == b
        Ask(stringResource(R.string.t_choose_a_pin), stringResource(R.string.t_4_to_12_digits), stringResource(R.string.t_save), { set = false }, enabled = ok, extra = {
            OutlinedTextField(a, { a = it.filter(Char::isDigit).take(12) }, label = { Text(stringResource(R.string.t_pin)) }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            OutlinedTextField(b, { b = it.filter(Char::isDigit).take(12) }, label = { Text(stringResource(R.string.t_again)) }, singleLine = true, isError = b.isNotEmpty() && !a.startsWith(b), visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
        }) { val v = a; set = false; scope.launch { val h = withContext(Dispatchers.Default) { "${v.length}#" + Secrets.hashPin(v) }; Lock.open.value = true; p.pin.value = h; p.pinFails.value = 0; HomeWidget.refresh(ctx) } }
    }
}
