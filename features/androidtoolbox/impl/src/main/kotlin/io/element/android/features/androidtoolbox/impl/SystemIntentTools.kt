/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities as Capabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class AndroidToolTarget(val packageName: String, val label: String, val supportedCommands: Set<String> = emptySet())

@Inject
class AndroidToolTargets(
    @ApplicationContext private val context: Context,
    private val preferences: AppPreferencesStore,
) {
    internal suspend fun selectedChat() = preferences.getAssistantChatFlow().first()?.takeIf { it.toolboxEnabled }

    fun supportsAppChoice(category: String): Boolean = category in intentActions

    fun candidates(category: String): List<AndroidToolTarget> {
        val routes = intentActions[category] ?: return emptyList()
        val packageManager = context.packageManager
        return routes.flatMap { route ->
            packageManager.toolHandlers(route.template).orEmpty().map { it to route.definition.command }
        }.groupBy { (app, _) -> app.packageName }
            .map { (packageName, handlers) ->
                val label = handlers.first().first.loadLabel(packageManager).toString()
                val commands = handlers.map { it.second }.toSet()
                val supported = if (commands.any { it.startsWith("clock.timer.") }) commands + Capabilities.CLOCK_TIMER_CURRENT else commands
                AndroidToolTarget(packageName, label, supported)
            }
            .sortedBy(AndroidToolTarget::label)
    }

    /** Take one snapshot for the node's command declaration. Absence alone does not prove that a package is visible. */
    fun excludedStandardCatalogCommands(chat: AssistantChat?): Set<String> = buildSet {
        val packageManager = context.packageManager
        for ((category, routes) in intentActions) {
            if (chat == null || category !in chat.toolCapabilities) {
                routes.mapTo(this) { it.definition.command }
                continue
            }
            for (route in routes) {
                val command = route.definition.command
                val packages = chat.eligibleToolApps(category, command).mapTo(mutableSetOf()) { it.packageName }
                if (packageManager.possibleToolTargets(route.template, packages, route.dataDependsOnArguments).isEmpty()) {
                    add(command)
                }
            }
        }
    }

    internal fun possibleToolTargets(intent: Intent, packageNames: Set<String>): Set<String> =
        context.packageManager.possibleToolTargets(intent, packageNames)

    @Suppress("DEPRECATION")
    fun notificationCandidates(): List<AndroidToolTarget> = context.packageManager
        .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).mapNotNull { result ->
            val app = result.activityInfo?.takeIf { it.enabled && it.exported && it.applicationInfo.enabled } ?: return@mapNotNull null
            AndroidToolTarget(app.packageName, app.applicationInfo.loadLabel(context.packageManager).toString())
        }.distinctBy(AndroidToolTarget::packageName).sortedBy(AndroidToolTarget::label)
}

@Suppress("DEPRECATION")
private fun PackageManager.toolHandlers(intent: Intent): List<ApplicationInfo>? = try {
    queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).mapNotNull { result ->
        result.activityInfo?.takeIf { it.enabled && it.exported && it.applicationInfo.isToolTargetEnabled() }?.applicationInfo
    }
} catch (_: SecurityException) {
    null
}

private fun ApplicationInfo.isToolTargetEnabled() = enabled && (flags and ApplicationInfo.FLAG_SUSPENDED) == 0

@Suppress("DEPRECATION")
private fun PackageManager.visibleToolApp(packageName: String): ApplicationInfo? = try {
    getApplicationInfo(packageName, 0)
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: SecurityException) {
    null
}

private fun PackageManager.possibleToolTargets(intent: Intent, packages: Set<String>, dataDependsOnArguments: Boolean = false): Set<String> {
    if (packages.isEmpty()) return emptySet()
    val handlers = toolHandlers(intent)?.mapTo(mutableSetOf()) { it.packageName }
    return packages.filterTo(mutableSetOf()) { packageName ->
        if (handlers?.contains(packageName) == true) return@filterTo true
        val app = visibleToolApp(packageName)
        // A template without the concrete URI cannot disprove an argument-dependent match.
        app == null || app.isToolTargetEnabled() && (handlers == null || dataDependsOnArguments)
    }
}

abstract class StandardIntentToolModule(
    override val capability: String,
    private val targets: AndroidToolTargets,
) : AndroidToolModule {
    private val actions = intentActions.getValue(capability).associateBy { it.definition.command }
    override val definitions = actions.values.map { it.definition }

    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String>,
    ): AndroidToolResult {
        val route = actions[command] ?: return failure(AndroidToolResult.Reason.UNKNOWN_COMMAND, "Unknown Android action.")
        val alias = params.appAlias()
        if ("app" in params && alias == null) return invalidToolParameters()
        val intent = route.create(JsonObject(params - "app")) ?: return invalidToolParameters()
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        val eligible = chat.eligibleToolApps(capability, command)
        val possible = if (alias == null) targets.possibleToolTargets(intent, eligible.mapTo(mutableSetOf()) { it.packageName }) else null
        val choice = chat.chooseToolApp(capability, command, alias, possible, "No permitted app can handle this Android action.")
        if (choice is AppChoice.Denied) return choice.error
        val app = (choice as AppChoice.Selected).app
        if (grants().isEmpty()) return unavailableToolConsent()
        val current = targets.selectedChat()
        if (current?.hasSameTargetAs(chat) != true || (alias == null && current.eligibleToolApps(capability, command) != eligible) ||
            current.chooseToolApp(capability, command, alias, possible) != choice
        ) return unavailableToolConsent()
        return launcher.submitIntent(intent, app.packageName)
    }
}

@ContributesIntoSet(AppScope::class, binding = binding<AndroidToolModule>())
class ClockIntentToolModule @Inject constructor(targets: AndroidToolTargets) : StandardIntentToolModule(Capabilities.CLOCK, targets)

@ContributesIntoSet(AppScope::class, binding = binding<AndroidToolModule>())
class CalendarIntentToolModule @Inject constructor(targets: AndroidToolTargets) : StandardIntentToolModule(Capabilities.CALENDAR, targets)

@ContributesIntoSet(AppScope::class, binding = binding<AndroidToolModule>())
class SmsIntentToolModule @Inject constructor(targets: AndroidToolTargets) : StandardIntentToolModule(Capabilities.SMS, targets)

@ContributesIntoSet(AppScope::class, binding = binding<AndroidToolModule>())
class EmailIntentToolModule @Inject constructor(targets: AndroidToolTargets) : StandardIntentToolModule(Capabilities.EMAIL, targets)

@ContributesIntoSet(AppScope::class, binding = binding<AndroidToolModule>())
class PhoneIntentToolModule @Inject constructor(targets: AndroidToolTargets) : StandardIntentToolModule(Capabilities.PHONE, targets)

internal fun failure(reason: AndroidToolResult.Reason, message: String) = AndroidToolResult.Failure(reason, message)
internal fun invalidToolParameters() = failure(AndroidToolResult.Reason.INVALID_PARAMS, "Invalid parameters for this Android action.")
internal fun unavailableToolConsent() = failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "The current Android action is no longer authorised.")

internal sealed interface AppChoice {
    data class Selected(val app: AssistantToolApp) : AppChoice
    data class Denied(val error: AndroidToolResult.Failure) : AppChoice
}

private fun AssistantChat.eligibleToolApps(category: String, command: String) =
    toolApps[category].orEmpty().filter { it.enabled && command in it.commands }

internal fun AssistantChat.chooseToolApp(
    category: String,
    command: String,
    alias: String?,
    available: Set<String>? = null,
    noAvailableApp: String = "No permitted app has an active session.",
): AppChoice {
    val eligible = eligibleToolApps(category, command)
    if (alias != null) {
        val selected = eligible.singleOrNull { it.alias == alias } ?: return AppChoice.Denied(unavailableToolConsent())
        if (available == null || selected.packageName in available) return AppChoice.Selected(selected)
        return AppChoice.Denied(failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The selected app has no matching active session."))
    }
    if (eligible.isEmpty()) return AppChoice.Denied(unavailableToolConsent())
    val choices = eligible.filter { available == null || it.packageName in available }
    if (choices.isEmpty()) return AppChoice.Denied(failure(AndroidToolResult.Reason.NOT_AVAILABLE, noAvailableApp))
    val default = choices.singleOrNull { it.alias == toolDefaultAppAliases[category] }
    val selected = default ?: choices.singleOrNull()
    if (selected != null) return AppChoice.Selected(selected)
    val names = choices.map { it.alias }.sorted().joinToString(", ")
    return AppChoice.Denied(failure(AndroidToolResult.Reason.TARGET_REQUIRED, "Choose one approved app alias: $names."))
}

internal fun JsonObject.appAlias() = textField("app")?.takeIf { it.matches(Regex("[a-z0-9][a-z0-9_-]{0,47}")) }
internal val appAliasSchema = buildJsonObject {
    put("type", "string")
}

internal fun parameterSchema(properties: Map<String, JsonObject> = emptyMap(), vararg required: String) = buildJsonObject {
    put("type", "object")
    if (properties.isNotEmpty()) put("properties", JsonObject(properties))
    put("additionalProperties", false)
    if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
}

internal fun integerSchema(min: Long, max: Long) = buildJsonObject {
    put("type", "integer")
    put("minimum", min)
    put("maximum", max)
}

internal fun JsonObject.integerField(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
internal const val MAX_CALENDAR_TIME = 4_102_444_800_000L

private class Argument(val schema: JsonObject, val isValid: (JsonObject, String) -> Boolean)
private fun int(min: Long, max: Long) = Argument(integerSchema(min, max)) { input, key -> input.integerField(key)?.let { it in min..max } == true }
private fun text(max: Int) = Argument(buildJsonObject {
    put("type", "string")
    put("minLength", 1)
    put("maxLength", max)
}) { input, key ->
    input.textField(key)?.let { it.length in 1..max && it.none { char -> char == '\u0000' } } == true
}
private fun JsonObject.textField(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(key: String) = checkNotNull(integerField(key))

private class IntentRoute(
    command: String,
    description: String,
    activityLabel: Int,
    val template: Intent,
    private val args: Map<String, Argument> = emptyMap(),
    private val required: Set<String> = emptySet(),
    val dataDependsOnArguments: Boolean = false,
    private val compose: (Intent, JsonObject) -> Intent? = { intent, _ -> intent },
) {
    val definition = AndroidToolDefinition(
        command, description, parameterSchema(args.mapValues { it.value.schema } + ("app" to appAliasSchema), *required.toTypedArray()),
        activityLabel = activityLabel,
        requiresTargetApp = true,
        supportsAppHandoff = true,
    )

    fun create(input: JsonObject): Intent? {
        if (!input.keys.containsAll(required) || input.keys.any { args[it]?.isValid?.invoke(input, it) != true }) return null
        return compose(Intent(template), input)
    }
}

private val label = mapOf("label" to text(120))
private val phone = Regex("\\+?[0-9]{1,24}")
private val email = Regex("[A-Za-z0-9.+'_%=-]+@[A-Za-z0-9.-]+\\.[A-Za-z0-9-]{2,}")
private fun normaliseNumber(number: String?) = number?.replace(Regex("[ ()-]"), "")?.takeIf(phone::matches)

private val intentActions = mapOf(
    Capabilities.CLOCK to listOf(
        IntentRoute(
            "clock.alarm.set", "Submit local alarm", R.string.screen_assistant_toolbox_alarm_set,
            Intent(AlarmClock.ACTION_SET_ALARM), label + mapOf("hour" to int(0, 23), "minute" to int(0, 59)), setOf("hour", "minute"),
        ) { intent, p -> intent.putExtra(AlarmClock.EXTRA_HOUR, p.number("hour").toInt()).putExtra(AlarmClock.EXTRA_MINUTES, p.number("minute").toInt())
            .putExtra(AlarmClock.EXTRA_MESSAGE, p.textField("label")).putExtra(AlarmClock.EXTRA_SKIP_UI, false) },
        IntentRoute("clock.alarm.show", "Show alarms", R.string.screen_assistant_toolbox_alarm_show, Intent(AlarmClock.ACTION_SHOW_ALARMS)),
        IntentRoute(
            "clock.alarm.dismiss", "Dismiss alarm", R.string.screen_assistant_toolbox_alarm_dismiss,
            Intent(AlarmClock.ACTION_DISMISS_ALARM), label,
        ) { intent, p ->
            val message = p.textField("label")
            val mode = if (message == null) AlarmClock.ALARM_SEARCH_MODE_NEXT else AlarmClock.ALARM_SEARCH_MODE_LABEL
            intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, mode).putExtra(AlarmClock.EXTRA_MESSAGE, message)
        },
        IntentRoute(
            "clock.alarm.snooze", "Snooze alarm", R.string.screen_tool_activity_clock_alarm_snooze,
            Intent(AlarmClock.ACTION_SNOOZE_ALARM), mapOf("minutes" to int(1, 60)),
        ) { intent, p -> intent.apply { p.integerField("minutes")?.let { putExtra(AlarmClock.EXTRA_ALARM_SNOOZE_DURATION, it.toInt()) } } },
        IntentRoute(
            "clock.timer.set", "Submit timer", R.string.screen_assistant_toolbox_timer_set, Intent(AlarmClock.ACTION_SET_TIMER),
            label + ("seconds" to int(1, 86_400)), setOf("seconds"),
        ) { intent, p -> intent.putExtra(AlarmClock.EXTRA_LENGTH, p.number("seconds").toInt())
            .putExtra(AlarmClock.EXTRA_MESSAGE, p.textField("label")).putExtra(AlarmClock.EXTRA_SKIP_UI, false) },
        IntentRoute("clock.timer.show", "Show timers", R.string.screen_assistant_toolbox_timer_show, Intent(AlarmClock.ACTION_SHOW_TIMERS)),
        IntentRoute("clock.timer.dismiss", "Clear expired", R.string.screen_assistant_toolbox_timer_dismiss,
            Intent(AlarmClock.ACTION_DISMISS_TIMER)),
    ),
    Capabilities.CALENDAR to listOf(IntentRoute(
        "calendar.event.draft", "Event draft (Unix ms)", R.string.screen_assistant_toolbox_calendar_draft,
        Intent(Intent.ACTION_INSERT).setDataAndType(CalendarContract.Events.CONTENT_URI, "vnd.android.cursor.dir/event"),
        mapOf("title" to text(240), "startMs" to int(1, MAX_CALENDAR_TIME), "durationMinutes" to int(1, 1440),
            "location" to text(240), "description" to text(2000)),
        setOf("title", "startMs", "durationMinutes"),
    ) { intent, p -> intent.putExtra(CalendarContract.Events.TITLE, p.textField("title"))
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, p.number("startMs"))
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, p.number("startMs") + p.number("durationMinutes") * 60_000L)
        .putExtra(CalendarContract.Events.EVENT_LOCATION, p.textField("location"))
        .putExtra(CalendarContract.Events.DESCRIPTION, p.textField("description")) }),
    Capabilities.SMS to listOf(IntentRoute(
        "messages.sms.draft", "SMS draft only", R.string.screen_assistant_toolbox_sms_draft, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
        mapOf("to" to text(40), "body" to text(2000)), setOf("to"),
        dataDependsOnArguments = true,
    ) { intent, p -> normaliseNumber(p.textField("to"))?.let { to ->
        intent.setData(Uri.fromParts("smsto", to, null)).putExtra("sms_body", p.textField("body"))
    } }),
    Capabilities.EMAIL to listOf(IntentRoute(
        "messages.email.draft", "Email draft only", R.string.screen_assistant_toolbox_email_draft, Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")),
        mapOf("to" to text(254), "subject" to text(240), "body" to text(2000)), setOf("to"),
        dataDependsOnArguments = true,
    ) { intent, p -> p.textField("to")?.takeIf(email::matches)?.let { to ->
        val query = listOf("subject", "body").mapNotNull { field -> p.textField(field)?.let { "$field=${Uri.encode(it)}" } }.joinToString("&")
        val data = "mailto:${Uri.encode(to, "@+")}" + if (query.isEmpty()) "" else "?$query"
        intent.setData(Uri.parse(data))
    } }),
    Capabilities.PHONE to listOf(IntentRoute(
        "phone.dial", "Open dialler only", R.string.screen_assistant_toolbox_dial, Intent(Intent.ACTION_DIAL, Uri.parse("tel:")),
        mapOf("number" to text(40)), setOf("number"),
        dataDependsOnArguments = true,
    ) { intent, p -> normaliseNumber(p.textField("number"))?.let { intent.setData(Uri.fromParts("tel", it, null)) } }),
)
