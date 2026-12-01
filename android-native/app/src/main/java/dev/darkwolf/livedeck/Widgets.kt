package dev.darkwolf.livedeck

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.Switch
import androidx.glance.appwidget.SwitchDefaults
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.ToggleableStateKey
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.action.actionStartActivity
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.compose.runtime.remember
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.unit.ColorProvider as GlanceColor
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.currentState
import androidx.compose.ui.unit.DpSize
import androidx.glance.LocalSize
import androidx.glance.appwidget.SizeMode
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.work.CoroutineWorker
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OutOfQuotaPolicy
import androidx.work.workDataOf
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.concurrent.TimeUnit

// --- Données des widgets : l'état du panneau gardé en cache ---

/** updatedAt : heure (ms) de l'état affiché ; stale : serveur injoignable, c'est le dernier état gardé en cache. */
private data class WidgetData(
    val status: DeckStatus?, val error: String?,
    val updatedAt: Long? = null, val stale: Boolean = false,
)

// Les widgets n'appellent jamais le serveur eux-mêmes : depuis Android 15, une appli en arrière-plan n'a
// le réseau que dans une tâche qui le demande (sinon « Unable to resolve host »). WidgetWorker télécharge
// l'état et les avatars avec cette contrainte, le garde ici, puis redessine les widgets.
private const val CACHE_PREF = "widgetStatus"
private const val CACHE_TIME_PREF = "widgetStatusTime"
private const val FAILED_PREF = "widgetFetchFailed"
private const val ERROR_PREF = "widgetFetchError"
private const val REFRESHING_PREF = "widgetRefreshing"

/** Verrou du widget Lives : interrupteurs figés pour éviter les fausses manips. */
private const val LOCK_PREF = "widgetLocked"
private fun widgetLocked(context: Context) = deckPrefs(context).getBoolean(LOCK_PREF, false)
private fun widgetRefreshing(context: Context) = deckPrefs(context).getBoolean(REFRESHING_PREF, false)

private fun loadWidgetData(context: Context): WidgetData {
    val prefs = deckPrefs(context)
    if (Api(prefs).token == null) return WidgetData(null, "Ouvre l'appli pour la jumeler")
    val failed = prefs.getBoolean(FAILED_PREF, false)
    val cached = prefs.getString(CACHE_PREF, null)
        ?: return WidgetData(null, if (failed) prefs.getString(ERROR_PREF, null) ?: "Serveur injoignable" else "Chargement…")
    return try {
        WidgetData(parseStatus(JSONObject(cached)), null, prefs.getLong(CACHE_TIME_PREF, 0), failed)
    } catch (e: Exception) {
        WidgetData(null, e.message ?: "Données illisibles")
    }
}

private fun avatarFile(context: Context, name: String) = File(context.cacheDir, "avatars/$name.png")

/** Chaînes dont le widget Lives peut afficher l'avatar : favorites et chaînes en live (les plus vues d'abord). */
private fun avatarChannels(status: DeckStatus) =
    (status.channels.filter { it.favorite } + status.channels.filter { it.live != null }.sortedByDescending { it.live?.viewers ?: 0 })
        .distinctBy { it.name }.take(80)

/** Télécharge l'état du panneau et les avatars utiles aux widgets (dans WidgetWorker, qui a le réseau). */
private suspend fun fetchWidgetData(context: Context): Boolean = withContext(Dispatchers.IO) {
    val prefs = deckPrefs(context)
    try {
        val json = Api(prefs).call("/status")
        prefs.edit().putString(CACHE_PREF, json.toString()).putLong(CACHE_TIME_PREF, System.currentTimeMillis())
            .putBoolean(FAILED_PREF, false).remove(ERROR_PREF).apply()
        avatarChannels(parseStatus(json)).forEach { c ->
            // Avatars Twitch uniquement (CDN public), comme les notifications
            val url = c.avatar?.takeIf { it.startsWith("https://static-cdn.jtvnw.net/") } ?: return@forEach
            val file = avatarFile(context, c.name)
            if (!file.exists() || System.currentTimeMillis() - file.lastModified() > 86_400_000) runCatching {
                file.parentFile?.mkdirs()
                URL(url).openStream().use { input -> file.outputStream().use { input.copyTo(it) } }
            }
        }
        true
    } catch (e: Exception) {
        prefs.edit().putBoolean(FAILED_PREF, true).putString(ERROR_PREF, e.message ?: "Serveur injoignable").apply()
        false
    }
}

/** Avatar rond (gardé 1 jour en cache) : anneau rouge si la chaîne est en live, grisé sinon. */
private fun avatar(context: Context, c: Channel, sizePx: Int): Bitmap? {
    val file = avatarFile(context, c.name)
    val raw = runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull() ?: return null

    val live = c.live != null
    val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val ring = if (live) sizePx * 0.09f else 0f
    val r = sizePx / 2f
    if (live) canvas.drawCircle(r, r, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE91916.toInt() })
    val inner = r - ring * 1.6f
    val scaled = Bitmap.createScaledBitmap(raw, (inner * 2).toInt().coerceAtLeast(1), (inner * 2).toInt().coerceAtLeast(1), true)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
            it.setLocalMatrix(android.graphics.Matrix().apply { setTranslate(r - inner, r - inner) })
        }
        if (!live) { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }); alpha = 150 }
    }
    if (live) canvas.drawCircle(r, r, r - ring, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() })
    canvas.drawCircle(r, r, inner, paint)
    return out
}

/** Heure de mise à jour : « 14:32 », « hier 22:10 » ou « 23/11 22:10 ». */
private fun clockLabel(t: Long): String {
    val day = { ms: Long -> java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate() }
    val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date(t))
    val today = java.time.LocalDate.now()
    return when (day(t)) {
        today -> time
        today.minusDays(1) -> "hier $time"
        else -> java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(java.util.Date(t))
    }
}

/** Fin de l'attente de 30 min après un drop (ms), ou null si elle est passée. */
private fun dropWaitUntil(c: Channel): Long? =
    c.lastDrop?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() + 30 * 60_000 }.getOrNull() }
        ?.takeIf { it > System.currentTimeMillis() }

/** Heure d'un instant ISO du serveur (« 09:04 », « hier 22:10 »…), ou null. */
private fun isoClock(iso: String?): String? =
    iso?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }?.let(::clockLabel)

// Après un appui, Glance garde le widget actif ~45 s et une mise à jour ne fait que le recomposer, sans
// relancer provideGlance : les données sont donc relues DANS la composition, à chaque nouvelle « version »
// écrite dans l'état Glance du widget (sinon cadenas et ⟳ semblent ne rien faire).
private val VersionKey = longPreferencesKey("version")

/** Redessine les widgets à partir du cache (sans réseau). */
private suspend fun renderWidgets(context: Context) {
    val version = System.currentTimeMillis()
    val manager = GlanceAppWidgetManager(context)
    for (widget in listOf(LivesWidget(), SummaryWidget())) runCatching {
        manager.getGlanceIds(widget.javaClass).forEach { id ->
            updateAppWidgetState(context, id) { it[VersionKey] = version }
            widget.update(context, id)
        }
    }
}

/** Rafraîchit les widgets (après une action, une alerte reçue, ⟳) : le ⟳ passe en violet le temps du téléchargement. */
suspend fun refreshWidgets(context: Context) {
    deckPrefs(context).edit().putBoolean(REFRESHING_PREF, true).apply()
    renderWidgets(context)
    WidgetWorker.runNow(context)
}

private val Purple = Color(0xFF9146FF)
private val textColor = ColorProvider(day = Color(0xFF18181B), night = Color(0xFFEFEFF1))
private val mutedColor = ColorProvider(day = Color(0xFF53535F), night = Color(0xFFADADB8))
private val okColor = ColorProvider(day = Color(0xFF15803D), night = Color(0xFF22C55E))
private val amberColor = ColorProvider(day = Color(0xFFB45309), night = Color(0xFFF59E0B))
private val accentColor = ColorProvider(day = Color(0xFF772CE8), night = Color(0xFFBF94FF))
private val liveColor = ColorProvider(day = Color(0xFFE91916), night = Color(0xFFFF5A55))
private val white = ColorProvider(day = Color.White, night = Color.White)

private val NameKey = ActionParameters.Key<String>("channel")
private val ChannelExtra = ActionParameters.Key<String>(EXTRA_CHANNEL)
private val ViewExtra = ActionParameters.Key<String>(EXTRA_VIEW)

/** Ouvre l'appli sur une vue de la liste (« fav », « todo », « live »…). */
private fun openView(view: String) = actionStartActivity<MainActivity>(actionParametersOf(ViewExtra to view))

// --- Widget « Lives » (4 × 3) : favoris, à farmer ou tous les lives, au choix ---

/** Vues du widget, dans l'ordre où l'appui sur le titre les fait défiler (mêmes clés que les vues de l'appli). */
private val LIVES_VIEWS = listOf("fav", "todo", "live")
private fun livesTitle(view: String) = when (view) {
    "todo" -> "🎯 À farmer"
    "live" -> "🔴 En live"
    else -> "★ Favoris"
}
private fun livesEmpty(view: String) = when (view) {
    "todo" -> "Rien à farmer en ce moment"
    "live" -> "Aucune chaîne en live"
    else -> "Aucune chaîne en favori : ajoute-en depuis l'appli"
}

/** Vue choisie pour CE widget (chaque widget posé garde la sienne). */
private val LivesViewKey = stringPreferencesKey("view")

private val NarrowSize = DpSize(180.dp, 110.dp)
private val WideSize = DpSize(250.dp, 180.dp)

class LivesWidget : GlanceAppWidget() {
    // Deux mises en page : étroite (avatar, nom, interrupteur) et complète
    override val sizeMode = SizeMode.Responsive(setOf(NarrowSize, WideSize))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val version = currentState(VersionKey) ?: 0L
            val view = currentState(LivesViewKey)?.takeIf { it in LIVES_VIEWS } ?: "fav"
            val data = remember(version) { loadWidgetData(context) }
            val channels = remember(version, view) {
                data.status?.let { visibleChannels(it, view, Sort.Status, "") }.orEmpty().take(40)
            }
            val avatars = remember(version, view) { channels.associate { it.name to avatar(context, it, 96) } }
            val locked = remember(version) { widgetLocked(context) }
            val refreshing = remember(version) { widgetRefreshing(context) }
            LivesContent(view, data, channels, avatars, locked, refreshing)
        }
    }
}

@Composable
private fun LivesContent(
    view: String, data: WidgetData, channels: List<Channel>, avatars: Map<String, Bitmap?>, locked: Boolean, refreshing: Boolean,
) {
    val narrow = LocalSize.current.width < WideSize.width
    val live = channels.count { it.live != null }
    val joined = channels.count { it.live != null && it.joined }
    Column(GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.widget_bg))) {
        Box(GlanceModifier.fillMaxWidth().height(3.dp).background(ImageProvider(R.drawable.widget_accent))) {}
        Column(GlanceModifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(GlanceModifier.defaultWeight()) {
                    // Titre : passe à la vue suivante ; ligne du dessous : ouvre l'appli sur cette vue
                    Text("${livesTitle(view)} ▾", maxLines = 1,
                        modifier = GlanceModifier.clickable(actionRunCallback<CycleViewAction>(actionParametersOf(ViewParam to view))),
                        style = TextStyle(color = accentColor, fontSize = 16.sp, fontWeight = FontWeight.Bold))
                    Text(
                        data.error ?: when (view) {
                            "fav" -> "$live en live sur ${channels.size}"
                            else -> "$live en live"
                        } + " · $joined chat${if (joined > 1) "s" else ""}",
                        maxLines = 1, modifier = GlanceModifier.clickable(openView(view)),
                        style = TextStyle(color = mutedColor, fontSize = 11.sp),
                    )
                }
                // Heure de la dernière mise à jour sous le ⟳ (orange + ⚠ = serveur injoignable, dernier état gardé),
                // sans ajouter de ligne à l'en-tête : la liste déborderait et une barre de défilement apparaîtrait
                Column(GlanceModifier.padding(horizontal = if (narrow) 3.dp else 6.dp).clickable(actionRunCallback<RefreshAction>()),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("⟳", style = TextStyle(color = if (refreshing) accentColor else textColor, fontSize = 18.sp))
                    data.updatedAt?.let {
                        Text(if (data.stale) "⚠ ${clockLabel(it)}" else clockLabel(it), maxLines = 1,
                            style = TextStyle(color = if (data.stale) amberColor else mutedColor, fontSize = 9.sp))
                    }
                }
                Text(if (locked) "🔒" else "🔓", modifier = GlanceModifier.padding(if (narrow) 4.dp else 8.dp)
                    .clickable(actionRunCallback<ToggleLockAction>()),
                    style = TextStyle(color = if (locked) accentColor else mutedColor, fontSize = 16.sp))
            }
            Spacer(GlanceModifier.height(4.dp))
            if (data.status != null && channels.isEmpty()) {
                Text(livesEmpty(view), modifier = GlanceModifier.padding(vertical = 12.dp),
                    style = TextStyle(color = mutedColor, fontSize = 13.sp))
            } else LazyColumn(GlanceModifier.fillMaxSize()) {
                items(channels, itemId = { it.name.hashCode().toLong() }) { c -> ChannelLine(c, avatars[c.name], locked, narrow, view) }
            }
        }
    }
}

@Composable
private fun ChannelLine(c: Channel, avatar: Bitmap?, locked: Boolean, narrow: Boolean, view: String) {
    Row(
        GlanceModifier.fillMaxWidth().padding(vertical = if (narrow) 3.dp else 5.dp)
            .clickable(actionStartActivity<MainActivity>(actionParametersOf(ChannelExtra to c.name))),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val avatarSize = if (narrow) 28.dp else 36.dp
        if (avatar != null) Image(ImageProvider(avatar), contentDescription = null, modifier = GlanceModifier.size(avatarSize))
        else Box(GlanceModifier.size(avatarSize)) {}
        Spacer(GlanceModifier.width(if (narrow) 8.dp else 10.dp))
        // Étroit : juste le nom (l'anneau rouge de l'avatar montre le live)
        if (narrow) Text(c.displayName, maxLines = 1, modifier = GlanceModifier.defaultWeight(),
            style = TextStyle(color = textColor, fontSize = 13.sp, fontWeight = FontWeight.Bold))
        else Column(GlanceModifier.defaultWeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.displayName, maxLines = 1, style = TextStyle(color = textColor, fontSize = 14.sp, fontWeight = FontWeight.Bold))
                c.live?.let {
                    Spacer(GlanceModifier.width(6.dp))
                    Text(" LIVE ", modifier = GlanceModifier.background(ImageProvider(R.drawable.widget_live)),
                        style = TextStyle(color = white, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    Spacer(GlanceModifier.width(5.dp))
                    // Heures et non durées : le widget n'est redessiné qu'aux mises à jour, une durée serait vite fausse
                    Text(formatViewers(it.viewers) + (isoClock(it.startedAt)?.let { t -> " · depuis $t" } ?: ""), maxLines = 1,
                        style = TextStyle(color = liveColor, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (chat, chatColor) = when {
                    !c.enabled -> "désactivé" to mutedColor
                    c.joined -> "● connecté" to okColor
                    else -> "si live" to amberColor
                }
                if (c.live == null) {
                    Text("hors ligne${isoClock(c.lastLive)?.let { " · $it" } ?: ""} · ", maxLines = 1, style = TextStyle(color = mutedColor, fontSize = 11.sp))
                }
                Text(chat, maxLines = 1, style = TextStyle(color = chatColor, fontSize = 11.sp))
                // À farmer : cartes qui manquent encore
                if (view == "todo") {
                    val missing = listOfNotNull("É".takeIf { "epic" !in c.cards }, "L".takeIf { "legendary" !in c.cards })
                    if (missing.isNotEmpty()) Text("  🃏 ${missing.joinToString(" ")}", maxLines = 1,
                        style = TextStyle(color = accentColor, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                }
                if (c.boostersToday > 0) {
                    Text("  🎁 ${c.boostersToday}", maxLines = 1, style = TextStyle(color = okColor, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                }
                dropWaitUntil(c)?.let {
                    Text("  ⏱ ${clockLabel(it)}", maxLines = 1, style = TextStyle(color = amberColor, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                }
            }
        }
        // Verrouillé : un interrupteur dessiné, sans action (un Switch sans action basculerait quand même à l'écran)
        if (locked) Box(GlanceModifier.size(width = 38.dp, height = 22.dp)
            .background(ImageProvider(if (c.enabled) R.drawable.widget_switch_on else R.drawable.widget_switch_off))) {}
        else Switch(
            checked = c.enabled,
            onCheckedChange = actionRunCallback<ToggleChatAction>(actionParametersOf(NameKey to c.name)),
            colors = SwitchDefaults.colors(
                checkedThumbColor = white,
                uncheckedThumbColor = ColorProvider(day = Color.White, night = Color(0xFFCCCCD4)),
                checkedTrackColor = ColorProvider(day = Purple, night = Purple),
                uncheckedTrackColor = ColorProvider(day = Color(0x33000000), night = Color(0x33FFFFFF)),
            ),
        )
    }
}

class LivesWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = LivesWidget()
}

// --- Widget « Résumé » (4 × 1) : l'essentiel en chiffres, chaque case ouvre la vue correspondante ---

private data class Tile(val value: String, val label: String, val color: GlanceColor, val view: String?)

private fun summaryTiles(s: DeckStatus): List<Tile> {
    val favLive = s.channels.count { it.favorite && it.live != null }
    val todo = s.channels.count { it.todo }
    val boosters = s.channels.sumOf { it.boostersToday }
    val unseen = s.inbox.count { !it.seen }
    val irc = when {
        s.ircPaused -> Tile("⏸", "IRC en pause", amberColor, null)
        !s.ircConnected -> Tile("✗", "IRC coupé", liveColor, null)
        else -> Tile("${s.joinedCount}/${s.maxConcurrent}", "chats", okColor, "live")
    }
    return listOf(
        Tile("$favLive", "favoris live", if (favLive > 0) liveColor else mutedColor, "watch"),
        Tile("$todo", "à farmer", if (todo > 0) accentColor else mutedColor, "todo"),
        irc,
        Tile("$boosters", "🎁 auj.", if (boosters > 0) okColor else mutedColor, null),
        Tile("$unseen", "🔔 alertes", if (unseen > 0) accentColor else mutedColor, null),
    )
}

class SummaryWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(150.dp, 40.dp), DpSize(250.dp, 40.dp), DpSize(320.dp, 40.dp)))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val version = currentState(VersionKey) ?: 0L
            val data = remember(version) { loadWidgetData(context) }
            val width = LocalSize.current.width
            // Les cases les moins utiles disparaissent quand le widget est étroit
            val tiles = data.status?.let(::summaryTiles)?.take(if (width < 250.dp) 3 else if (width < 320.dp) 4 else 5)
            Row(
                GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.widget_bg)).padding(horizontal = 8.dp)
                    .clickable(actionStartActivity<MainActivity>()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (tiles == null) Text(data.error ?: "Chargement…", maxLines = 1, modifier = GlanceModifier.defaultWeight().padding(horizontal = 4.dp),
                    style = TextStyle(color = mutedColor, fontSize = 12.sp))
                else tiles.forEach { t ->
                    Column(
                        GlanceModifier.defaultWeight().padding(vertical = 4.dp)
                            .clickable(t.view?.let(::openView) ?: actionStartActivity<MainActivity>()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(t.value, maxLines = 1, style = TextStyle(color = t.color, fontSize = 17.sp, fontWeight = FontWeight.Bold))
                        Text(t.label, maxLines = 1, style = TextStyle(color = mutedColor, fontSize = 10.sp))
                    }
                }
                data.updatedAt?.let {
                    Column(GlanceModifier.padding(start = 4.dp).clickable(actionRunCallback<RefreshAction>()),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("⟳", style = TextStyle(color = textColor, fontSize = 14.sp))
                        Text(if (data.stale) "⚠ ${clockLabel(it)}" else clockLabel(it), maxLines = 1,
                            style = TextStyle(color = if (data.stale) amberColor else mutedColor, fontSize = 9.sp))
                    }
                }
            }
        }
    }
}

class SummaryWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SummaryWidget()
}

// --- Actions des widgets ---

private val ViewParam = ActionParameters.Key<String>("view")

/** Appui sur le titre du widget Lives : vue suivante (favoris → à farmer → en live). */
class CycleViewAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val current = parameters[ViewParam] ?: "fav"
        val next = LIVES_VIEWS[(LIVES_VIEWS.indexOf(current) + 1) % LIVES_VIEWS.size]
        updateAppWidgetState(context, glanceId) { it[LivesViewKey] = next; it[VersionKey] = System.currentTimeMillis() }
        LivesWidget().update(context, glanceId)
    }
}

class ToggleLockAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        // Inverse l'état enregistré, pas celui affiché (qui peut avoir un temps de retard)
        val lock = !widgetLocked(context)
        deckPrefs(context).edit().putBoolean(LOCK_PREF, lock).apply()
        // Déverrouillé : se referme tout seul après RELOCK_MINUTES, pour qu'un oubli ne laisse pas le panneau ouvert
        val wm = WorkManager.getInstance(context)
        if (lock) wm.cancelUniqueWork(RELOCK_WORK)
        else wm.enqueueUniqueWork(RELOCK_WORK, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<RelockWorker>().setInitialDelay(RELOCK_MINUTES, TimeUnit.MINUTES).build())
        renderWidgets(context)
    }
}

class ToggleChatAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val name = parameters[NameKey] ?: return
        val on = parameters[ToggleableStateKey] ?: return
        if (widgetLocked(context)) return renderWidgets(context)
        WidgetWorker.command(context, if (on) "/channels/join" else "/channels/part", JSONObject().put("channels", JSONArray().put(name))) { status ->
            val arr = status.optJSONArray("channels") ?: return@command
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.takeIf { it.optString("name") == name }?.put("enabled", on)
        }
    }
}

private const val RELOCK_WORK = "widgets-relock"
private const val RELOCK_MINUTES = 2L

/** Referme le cadenas du widget (lancé RELOCK_MINUTES après un déverrouillage). */
class RelockWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        deckPrefs(applicationContext).edit().putBoolean(LOCK_PREF, true).apply()
        renderWidgets(applicationContext)
        return Result.success()
    }
}

class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) = refreshWidgets(context)
}

/**
 * Téléchargement des données des widgets, toujours dans une tâche qui demande le réseau (seul moyen d'y
 * avoir accès en arrière-plan) : toutes les 15 min, à la demande (⟳, alerte reçue) et pour les actions
 * des widgets (interrupteur d'un chat), qui passent par ici pour la même raison.
 */
class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = deckPrefs(ctx)
        // Tâche des 15 min : passe par la file, pour ne jamais télécharger en même temps qu'une action
        if (inputData.getBoolean(KEY_PERIODIC, false)) { runNow(ctx); return Result.success() }
        val path = inputData.getString(KEY_PATH)
        if (path != null) {
            runCatching { Api(prefs).call(path, inputData.getString(KEY_BODY)?.let(::JSONObject)) }
            pendingCommands(ctx, -1)
        } else if (pendingCommands(ctx, 0) > 0) {
            // Une action attend derrière : c'est elle qui téléchargera l'état (sinon l'ancien état écraserait
            // la modif déjà affichée, et l'interrupteur reviendrait en arrière un instant)
            return Result.success()
        }
        val ok = Api(prefs).token == null || fetchWidgetData(ctx)
        prefs.edit().putBoolean(REFRESHING_PREF, false).apply()
        renderWidgets(ctx)
        // Serveur injoignable : Android relancera plus tard, avec un délai croissant
        return if (ok || runAttemptCount >= 5) Result.success() else Result.retry()
    }

    /** Avant Android 12, une tâche prioritaire tourne comme service de premier plan : il lui faut une notification. */
    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        0x77696467,
        NotificationCompat.Builder(applicationContext, CHANNEL_QUIET).setSmallIcon(R.drawable.ic_stat_deck)
            .setContentTitle("Mise à jour du widget").setSilent(true).build(),
    )

    companion object {
        private const val KEY_PATH = "path"
        private const val KEY_BODY = "body"
        private const val KEY_PERIODIC = "periodic"
        private const val QUEUE = "widgets-now"
        private const val PENDING_PREF = "widgetPendingCommands"
        private const val PENDING_TIME_PREF = "widgetPendingTime"
        private val pendingLock = Any()

        /**
         * Nombre d'actions en attente dans la file (ajoute [delta]). Oublié au bout de 5 min sans nouvelle
         * action : une action perdue (appli tuée) ne doit pas bloquer les rafraîchissements.
         */
        private fun pendingCommands(context: Context, delta: Int): Int = synchronized(pendingLock) {
            val prefs = deckPrefs(context)
            val now = System.currentTimeMillis()
            val fresh = now - prefs.getLong(PENDING_TIME_PREF, 0) < 5 * 60_000
            val n = ((if (fresh) prefs.getInt(PENDING_PREF, 0) else 0) + delta).coerceAtLeast(0)
            prefs.edit().putInt(PENDING_PREF, n).apply { if (delta > 0) putLong(PENDING_TIME_PREF, now) }.commit()
            n
        }
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "widgets", ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<WidgetWorker>(15, TimeUnit.MINUTES).setConstraints(online)
                    .setInputData(workDataOf(KEY_PERIODIC to true)).build(),
            )
        }

        private fun request(data: Data = Data.EMPTY) = OneTimeWorkRequestBuilder<WidgetWorker>()
            .setConstraints(online).setInputData(data)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()

        /**
         * Rafraîchissement immédiat (ou dès que le réseau revient). Actions et rafraîchissements passent par
         * une seule file, exécutée dans l'ordre : jamais deux téléchargements ou une action en même temps.
         */
        fun runNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
        }

        /**
         * Action d'un widget envoyée au serveur, puis rafraîchissement. [patch] applique tout de suite le
         * changement au cache : sans ça, le widget redessiné en attendant le serveur remettrait l'interrupteur
         * dans l'ancien état avant de revenir au nouveau.
         */
        suspend fun command(context: Context, path: String, body: JSONObject, patch: (JSONObject) -> Unit) {
            val prefs = deckPrefs(context)
            prefs.getString(CACHE_PREF, null)?.let { cached ->
                runCatching { JSONObject(cached).also(patch) }.getOrNull()
                    ?.let { prefs.edit().putString(CACHE_PREF, it.toString()).apply() }
            }
            prefs.edit().putBoolean(REFRESHING_PREF, true).apply()
            pendingCommands(context, +1)
            renderWidgets(context)
            WorkManager.getInstance(context).enqueueUniqueWork(QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE,
                request(workDataOf(KEY_PATH to path, KEY_BODY to body.toString())))
        }
    }
}
