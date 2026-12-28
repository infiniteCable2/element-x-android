/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val MANAGEMENT_SETTINGS = "users.management.settings"

internal enum class MessageField(val path: String, val read: Int, val description: Int, val question: Int) {
    Reactions("messages.ackReactionScope", R.string.reaction_read, R.string.reaction_explanation, R.string.reaction_review),
    Notices("messages.modelFallbackNotices", R.string.notice_read, R.string.notice_explanation, R.string.notice_review);

    fun label(scope: MessageAudience): Int = when (this) {
        Reactions -> scope.reactionLabel
        Notices -> checkNotNull(scope.noticeLabel)
    }

    fun decode(value: JsonElement): MessageAudience = MessageAudience.entries.single {
        (this != Notices || it.noticeLabel != null) && value == (it.wire?.let(::JsonPrimitive) ?: JsonNull)
    }
}

internal enum class MessageAudience(val wire: String?, val reactionLabel: Int, val noticeLabel: Int? = null) {
    Default(null, R.string.reaction_default, R.string.notice_default),
    Mentions("group-mentions", R.string.reaction_mentions),
    Groups("group-all", R.string.reaction_groups),
    Direct("direct", R.string.reaction_direct, R.string.notice_direct),
    All("all", R.string.reaction_all, R.string.notice_all),
    Off("off", R.string.reaction_off, R.string.reaction_off),
    None("none", R.string.reaction_off),
}

internal enum class ChangeEffect(val wire: String, val label: Int) {
    Live("live", R.string.reaction_live),
    Reload("reload", R.string.reaction_reload),
    Restart("restart", R.string.reaction_restart),
}

internal data class MessageChange(val atMs: Long, val before: MessageAudience, val after: MessageAudience)

internal data class MessageSetting(
    val value: MessageAudience,
    val effective: MessageAudience,
    val live: MessageAudience,
    val channels: Int,
    val accounts: Int,
    val options: List<MessageAudience>,
    val history: List<MessageChange>,
    val field: MessageField = MessageField.Reactions,
) {
    val select = CompletableDeferred<MessageAudience?>()
}

internal data class MessageReview(
    val before: MessageAudience,
    val after: MessageAudience,
    val effect: ChangeEffect,
    val field: MessageField = MessageField.Reactions,
) {
    val confirm = CompletableDeferred<Boolean>()
}

private fun JsonElement.fields(vararg names: String): JsonObject {
    check(this is JsonObject && keys == names.toSet())
    return this
}

private fun JsonObject.token(name: String) = identifier(name).also { check(ENROLLMENT_REVIEW_ID.matches(it)) }

private fun JsonObject.countOf(key: String): Int {
    val number = getValue(key) as JsonPrimitive
    check(!number.isString)
    return checkNotNull(number.intOrNull).also { check(it >= 0) }
}

private fun JsonObject.history(current: MessageAudience, field: MessageField): List<MessageChange> {
    val rows = getValue("history") as JsonArray
    check(rows.size <= 5)
    var expected = current
    return rows.map {
        val change = it.fields("atMs", "before", "after")
        val time = change.getValue("atMs") as JsonPrimitive
        val atMs = checkNotNull(time.longOrNull)
        check(!time.isString && atMs in 1..253402300799999L)
        val before = field.decode(change.getValue("before"))
        val after = field.decode(change.getValue("after"))
        check(after == expected && before != after)
        expected = before
        MessageChange(atMs, before, after)
    }
}

private fun JsonObject.setting(field: MessageField): MessageSetting {
    check(identifier("field") == field.path)
    val overrides = getValue("overrides")
    val counts = when (field) {
        MessageField.Reactions -> overrides.fields("channels", "accounts")
        MessageField.Notices -> {
            check(overrides == JsonNull)
            null
        }
    }
    val options = (getValue("choices") as JsonArray).map(field::decode)
    val current = field.decode(getValue("value"))
    check(options.isNotEmpty() && options.distinct() == options && MessageAudience.Default !in options)
    check(current == MessageAudience.Default || current in options)
    // The native schema accepts two equivalent spellings for disabled reactions.
    val choices = (listOf(MessageAudience.Default) + options).filter { field.label(it) != field.label(current) }
    return MessageSetting(
        current, field.decode(getValue("effective")), field.decode(getValue("live")),
        counts?.countOf("channels") ?: 0, counts?.countOf("accounts") ?: 0, choices, history(current, field), field,
    )
}

/** The review and the single-use write stay on this confirmed connection. Never retry a write. */
internal suspend fun editMessageSetting(
    session: AssistantOperatorSession,
    field: MessageField = MessageField.Reactions,
    select: suspend (MessageSetting) -> MessageAudience?,
    review: suspend (MessageReview) -> Boolean,
    beforeWrite: () -> Unit,
): Int? {
    check(MANAGEMENT_SETTINGS in session.methods)
    val read = session.request(MANAGEMENT_SETTINGS, buildJsonObject {
        put("operation", "read")
        put("field", field.path)
    })
        .fields("reviewId", "field", "value", "effective", "live", "overrides", "choices", "history")
    val reviewId = read.token("reviewId")
    val setting = read.setting(field)
    val choice = select(setting) ?: return null
    check(choice in setting.options)
    val preview = session.request(MANAGEMENT_SETTINGS, buildJsonObject {
        put("operation", "preview")
        put("field", field.path)
        put("reviewId", reviewId)
        put("value", choice.wire?.let(::JsonPrimitive) ?: JsonNull)
    })
    if (preview == buildJsonObject { put("outcome", "reload") }) return R.string.reaction_changed
    val plan = preview.fields("planId", "field", "before", "value", "effect")
    val planId = plan.token("planId")
    check(plan.identifier("field") == field.path)
    check(field.decode(plan.getValue("before")) == setting.value && field.decode(plan.getValue("value")) == choice)
    val effect = ChangeEffect.entries.single { it.wire == plan.identifier("effect") }
    if (!review(MessageReview(setting.value, choice, effect, field)) || effect == ChangeEffect.Restart) return null
    beforeWrite()
    val receipt = session.request(MANAGEMENT_SETTINGS, buildJsonObject {
        put("operation", "apply")
        put("planId", planId)
    }).fields("planId", "outcome")
    check(receipt.token("planId") == planId)
    return if (receipt.identifier("outcome") == "saved") R.string.reaction_saved else R.string.reaction_check
}
