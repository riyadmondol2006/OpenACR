package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.app.SearchManager
import android.content.Intent
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.collectAsLazyPagingItems
import com.riyadm.openacr.Graph
import com.riyadm.openacr.data.Contact
import com.riyadm.openacr.data.Filter
import com.riyadm.openacr.data.Kind
import com.riyadm.openacr.data.Names
import com.riyadm.openacr.data.RecordingRow
import com.riyadm.openacr.data.Rule
import com.riyadm.openacr.data.RuleMode
import com.riyadm.openacr.record.setRule
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/** Keeps the lists while other screens are open on top, so coming back finds the same place. */
class PeopleModel : ViewModel() {
    val query = MutableStateFlow("")
    val people = query.debounce { if (it.isEmpty()) 0L else 150L }.flatMapLatest { q -> Pager(PagingConfig(50, enablePlaceholders = false)) { Graph.db.recordings().people(q.trim().lowercase()) }.flow }.cachedIn(viewModelScope)
}

class PersonModel : ViewModel() {
    private var flow: Flow<PagingData<RecordingRow>>? = null
    fun rows(f: Filter) = flow ?: Pager(PagingConfig(60, enablePlaceholders = false)) { Graph.db.recordings().page(f.rows()) }.flow.cachedIn(viewModelScope).also { flow = it }
}

@Composable
fun PeopleScreen(go: (String) -> Unit, model: PeopleModel = viewModel()) {
    val q by model.query.collectAsStateWithLifecycle()
    val people = model.people.collectAsLazyPagingItems()
    val rules by remember { Graph.db.misc().rules() }.collectAsStateWithLifecycle(emptyList())
    val ctx = LocalContext.current
    Page(stringResource(R.string.t_people), null) {
        item { OutlinedTextField(q, { model.query.value = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.t_name_or_number)) }, singleLine = true, shape = MaterialTheme.shapes.large) }
        item { Group { Item(stringResource(R.string.t_rules_for_callers), if (rules.isEmpty()) stringResource(R.string.t_always_never_or_star_person_by) else pluralStringResource(R.plurals.people_with_rule, rules.size, rules.size), Icons.AutoMirrored.Rounded.Rule, onClick = { go("rules") }) } }
        items(people.itemCount) { i ->
            val p = people[i] ?: return@items
            Row(Modifier.fillMaxWidth().clickable { go(personRoute(p.numberKey, p.name)) }.heightIn(min = 64.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(p.name, p.number, Kind.PHONE)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title(ctx, if (p.appPackage != null) Kind.VOIP else Kind.PHONE, p.name, p.number, p.appPackage), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(pluralStringResource(R.plurals.recordings, p.calls, p.calls) + " · " + ago(ctx, p.lastAt), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when (rules.firstOrNull { it.numberKey == p.numberKey }?.record) { RuleMode.NEVER -> Icon(Icons.Rounded.Block, stringResource(R.string.t_never_recorded), tint = MaterialTheme.colorScheme.onSurfaceVariant); RuleMode.ALWAYS -> Dot(voices.record); else -> {} }
            }
        }
        if (people.itemCount == 0 && people.loadState.refresh is LoadState.NotLoading) item { Empty(Icons.Rounded.Group, stringResource(R.string.t_nobody_here_yet), stringResource(R.string.t_everyone_you_have_a_recording_with)) }
    }
}

@Composable
private fun RuleChoice(mode: RuleMode, pick: (RuleMode) -> Unit) = SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
    listOf(RuleMode.DEFAULT to stringResource(R.string.t_as_usual), RuleMode.ALWAYS to stringResource(R.string.t_always), RuleMode.NEVER to stringResource(R.string.t_never)).forEachIndexed { i, (m, l) -> SegmentedButton(mode == m, { pick(m) }, SegmentedButtonDefaults.itemShape(i, 3)) { Text(l, maxLines = 1) } }
}

@Composable
fun PersonScreen(key: String?, name: String?, back: () -> Unit, open: (Long) -> Unit, go: (String) -> Unit, model: PersonModel = viewModel()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clip = LocalClipboard.current
    val rows = remember { model.rows(Filter(person = key, personName = if (key == null) name else null, nobody = key == null && name == null)) }.collectAsLazyPagingItems()
    val rule by remember { Graph.db.misc().watchRule(key.orEmpty()) }.collectAsStateWithLifecycle(null)
    val first = if (rows.itemCount > 0) rows.peek(0) else null
    val number = first?.number
    val contact by produceState<Contact?>(null, number) { value = Graph.contacts.find(number) }
    val who = if (key == null && name == null) stringResource(R.string.unknown_caller) else first?.let { title(ctx, it.kind, it.name, it.number, it.appPackage) } ?: name ?: ""
    val actions = rememberRowActions()
    fun start(i: Intent) { runCatching { ctx.startActivity(i) } }
    Page(who, back) {
        if (key != null && number != null) {
            item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(stringResource(R.string.t_record_calls_with_this_person), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant); RuleChoice(rule?.record ?: RuleMode.DEFAULT) { m -> scope.launch { setRule(key, number, first.name, mode = m) } } } }
            item {
                Group {
                    Toggle(stringResource(R.string.t_star_every_recording), null, rule?.star == true, Icons.Rounded.Star) { on -> scope.launch { setRule(key, number, first.name, star = on) } }
                    Divide(); Item(stringResource(R.string.t_call), number, Icons.Rounded.Call, onClick = { dial(ctx, number) })
                    Divide(); Item(stringResource(R.string.t_copy_number), null, Icons.Rounded.ContentCopy, onClick = { scope.launch { clip.setClipEntry(android.content.ClipData.newPlainText("", number).toClipEntry()) } })
                    val u = contact?.uri
                    Divide()
                    if (u != null) Item(stringResource(R.string.t_open_contact), null, Icons.Rounded.Person, onClick = { start(Intent(Intent.ACTION_VIEW, u)) })
                    else {
                        Item(stringResource(R.string.t_add_to_contacts), null, Icons.Rounded.PersonAdd, onClick = { start(Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE).putExtra(ContactsContract.Intents.Insert.PHONE, number)) })
                        Divide(); Item(stringResource(R.string.t_who_is_this), stringResource(R.string.t_search_the_web_for_this_number), Icons.Rounded.TravelExplore, onClick = { start(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, "\"$number\"")) })
                    }
                }
            }
        }
        items(rows.itemCount) { i -> rows[i]?.let { r -> RecordingItem(r, false, false, { open(r.id) }, { open(r.id) }, { actions.play(r.id) }) } }
    }
}

@Composable
fun RulesScreen(back: () -> Unit) {
    val rules by remember { Graph.db.misc().rules() }.collectAsStateWithLifecycle(emptyList())
    val unknown by Graph.prefs.unknownNumbers.state()
    val scope = rememberCoroutineScope()
    var typing by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<Rule?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res -> res.data?.data?.let { u -> scope.launch { Graph.contacts.numberOf(u)?.let { (n, who) -> Names.key(n)?.let { k -> edit = Graph.db.misc().rule(k) ?: Rule(k, n, who, RuleMode.ALWAYS) } } } } }
    Page(stringResource(R.string.t_rules_for_callers), back) {
        item { Group { Choose(stringResource(R.string.t_numbers_not_in_contacts), unknown, listOf("default" to stringResource(R.string.t_as_usual), "always" to stringResource(R.string.t_always_record), "never" to stringResource(R.string.t_never_record))) { Graph.prefs.unknownNumbers.value = it } } }
        item {
            Group(stringResource(R.string.t_add_someone)) {
                Item(stringResource(R.string.t_choose_from_contacts), null, Icons.Rounded.PersonAdd, onClick = { runCatching { pick.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) } })
                Divide(); Item(stringResource(R.string.t_type_a_number), null, Icons.Rounded.Add, onClick = { typing = true })
            }
        }
        if (rules.isNotEmpty()) item {
            Group(stringResource(R.string.t_people_with_a_rule)) {
                rules.forEachIndexed { i, r ->
                    if (i > 0) Divide()
                    val what = listOfNotNull(when (r.record) { RuleMode.ALWAYS -> stringResource(R.string.t_always_record); RuleMode.NEVER -> stringResource(R.string.t_never_record); else -> null }, if (r.star) stringResource(R.string.t_star_every_recording) else null).joinToString(" · ")
                    Item(r.name ?: r.number, what, onClick = { edit = r }, end = { IconButton({ scope.launch { Graph.db.misc().dropRule(r.numberKey) } }) { Icon(Icons.Rounded.Delete, stringResource(R.string.t_remove_rule)) } })
                }
            }
        }
    }
    if (typing) AskText(stringResource(R.string.t_type_a_number), "", stringResource(R.string.t_phone_number), stringResource(R.string.t_next), dismiss = { typing = false }) { n -> Names.key(n)?.let { k -> scope.launch { edit = Graph.db.misc().rule(k) ?: Rule(k, n.trim(), Graph.contacts.find(n)?.name, RuleMode.ALWAYS) } } }
    edit?.let { r ->
        var mode by remember(r) { mutableStateOf(r.record) }
        var star by remember(r) { mutableStateOf(r.star) }
        Ask(r.name ?: r.number, stringResource(R.string.t_record_calls_with_this_person), stringResource(R.string.t_save), { edit = null }, extra = { RuleChoice(mode) { mode = it }; Toggle(stringResource(R.string.t_star_every_recording), null, star) { star = it } }) { scope.launch { setRule(r.numberKey, r.number, r.name, mode, star) }; edit = null }
    }
}
