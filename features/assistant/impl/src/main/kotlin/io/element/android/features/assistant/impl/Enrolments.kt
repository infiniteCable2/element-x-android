/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

interface Enrolments {
    suspend fun inbox(account: SessionId): EnrolInbox?
    suspend fun send(account: SessionId, command: EnrolCommand): EnrolReply?
}

class EnrolInbox(
    val account: String,
    val loginDevice: String,
    val reviewer: Boolean,
    val creator: String,
    val device: String,
    val grant: String,
    val expires: Long,
    val rows: List<EnrolRow>,
    val recoveryUsers: List<String> = emptyList(),
    val lockActions: Map<String, EnrolPurpose> = emptyMap(),
    val logoutDevices: Map<String, Map<String, String>> = emptyMap(),
    val incompleteSessions: List<String> = emptyList(),
    val approval: MatrixApproval = MatrixApproval.Independent,
) {
    fun canApply(row: EnrolRow): Boolean = when (row.purpose) {
        EnrolPurpose.Logout -> logoutDevices[row.user]?.containsKey(row.targetDevice) == true
        else -> lockActions[row.user] == row.purpose
    }
}

class EnrolRow(
    val ref: String,
    val user: String,
    val state: EnrolState,
    val expires: Long,
    val progress: String? = null,
    val purpose: EnrolPurpose = EnrolPurpose.Create,
    val targetDevice: String? = null,
) {
    val recovery get() = purpose == EnrolPurpose.Recover
}

// Secret-bearing responses are never saved, logged, copied to the inbox or included in toString().
class EnrolReply(val row: EnrolRow, val proof: String? = null, val code: String? = null, val lifetime: Long? = null, val until: Long = row.expires) {
    fun current(inbox: EnrolInbox, now: Long): Boolean {
        if (minOf(row.expires, inbox.expires, until) <= now) return false
        return inbox.rows.any {
            it.ref == row.ref && it.user == row.user && it.targetDevice == row.targetDevice &&
                it.purpose == row.purpose && it.state == row.state && it.expires > now &&
                ((code != null && !inbox.reviewer && it.progress == "waiting") || (proof != null && inbox.reviewer))
        }
    }
}

enum class EnrolState { Pending, Approved, Creating, Created, Issued, Admitted, Cancelled, Uncertain, Conflict, Applied }
enum class EnrolAction { Prepare, Recover, Lock, Unlock, Logout, Review, Approve, Issue, Apply, Cancel }

enum class EnrolPurpose(val wire: String, val request: EnrolAction, val approval: String, val execution: String) {
    Create("create_local", EnrolAction.Prepare, "approve", "create"),
    Recover("recover_local", EnrolAction.Recover, "authorize_recovery", "issue"),
    Lock("lock_local", EnrolAction.Lock, "authorize_lock", "apply_lock"),
    Unlock("unlock_local", EnrolAction.Unlock, "authorize_unlock", "apply_unlock"),
    Logout("logout_local", EnrolAction.Logout, "authorize_logout", "apply_logout");

    val requiresApply get() = this == Lock || this == Unlock || this == Logout
}

internal enum class CreationBlock { Busy, Existing, Recovery }

internal fun EnrolInbox.address(name: String) = "@$name:${creator.substringAfter(':')}"

internal fun EnrolInbox.busy(user: String) = rows.any {
    it.user == user && it.state in setOf(EnrolState.Pending, EnrolState.Approved, EnrolState.Creating)
}

// Positive evidence from this inbox only. Synapse still decides whether a new name is available.
internal fun EnrolInbox.creationBlock(user: String): CreationBlock? = when {
    user == account || user == creator -> CreationBlock.Existing
    busy(user) -> CreationBlock.Busy
    user in recoveryUsers -> CreationBlock.Recovery
    user in lockActions || user in incompleteSessions -> CreationBlock.Existing
    rows.any { it.user == user && it.state in setOf(EnrolState.Created, EnrolState.Issued, EnrolState.Admitted) } -> CreationBlock.Existing
    else -> null
}

internal val localName = Regex("[a-z][a-z0-9._-]{0,47}")
private val id = Regex("[a-f0-9]{32}")
internal val matrixDeviceId = Regex("[A-Za-z0-9._-]{1,64}")
private val progress = setOf("waiting", "expired", "consumed", "device_registered", "device_seen", "ambiguous", "unknown")

class EnrolCommand @JvmOverloads constructor(
    val box: EnrolInbox,
    val action: EnrolAction,
    val row: EnrolRow? = null,
    private val name: String? = null,
    private val review: EnrolReply? = null,
    val targetDevice: String? = row?.targetDevice,
    private val signature: String? = null,
) {
    val purpose = row?.purpose ?: EnrolPurpose.entries.single { it.request == action }
    val user = row?.user ?: if (action == EnrolAction.Prepare) box.address(requireNotNull(name)) else requireNotNull(name)

    private val operation = when (action) {
        EnrolAction.Issue, EnrolAction.Apply -> purpose.execution
        EnrolAction.Approve -> purpose.approval
        else -> action.name.lowercase()
    }

    fun body(now: Long) = buildJsonObject {
        require(now < box.expires)
        require((targetDevice != null) == (purpose == EnrolPurpose.Logout))
        require(row == null || row.targetDevice == targetDevice)
        val execution = action == EnrolAction.Issue || action == EnrolAction.Apply
        val personal = box.approval == MatrixApproval.Device
        require((personal && execution) == (signature != null))
        val executable = if (personal) EnrolState.Pending else EnrolState.Approved
        if (signature != null) {
            require(!box.reviewer && row != null && row in box.rows)
            put("signature", signature)
        }
        put("action", operation)
        if (row == null) {
            require(!box.reviewer && name != null && action == purpose.request)
            if (purpose == EnrolPurpose.Create) {
                require(localName.matches(name) && box.creationBlock(user) == null)
                put("local", name)
            } else if (targetDevice != null) {
                put("user", user)
                put("target_device", targetDevice)
                put("ticket", box.logoutDevices.getValue(user).getValue(targetDevice))
            } else {
                require(if (purpose.requiresApply) box.lockActions[user] == purpose else user in box.recoveryUsers)
                put("user", user)
            }
            put("grant", box.grant)
        } else {
            require(row in box.rows && now < row.expires)
            put("ref", row.ref)
            when (action) {
                EnrolAction.Review -> require(box.reviewer && row.state == EnrolState.Pending)
                EnrolAction.Approve -> {
                    require(box.reviewer && review != null && review.current(box, now) && review.row.ref == row.ref)
                    put("confirmation", checkNotNull(review.proof))
                    targetDevice?.let { put("target_device", it) }
                    put("user", user)
                }
                EnrolAction.Issue -> {
                    require(!box.reviewer && row.state == executable)
                    require(!purpose.requiresApply && (!row.recovery || user in box.recoveryUsers))
                    put("user", user)
                }
                EnrolAction.Apply -> {
                    require(!box.reviewer && row.state == executable && purpose.requiresApply && box.canApply(row))
                    targetDevice?.let { put("target_device", it) }
                    put("user", user)
                }
                EnrolAction.Cancel -> require(row.state in setOf(EnrolState.Pending, EnrolState.Approved, EnrolState.Issued))
                EnrolAction.Prepare, EnrolAction.Recover, EnrolAction.Lock, EnrolAction.Unlock, EnrolAction.Logout -> error("Invalid operation")
            }
        }
    }.toString()
}

private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.also { require(it.isString) }.content
private fun JsonObject.ms(name: String, limit: Long = 120000) = getValue(name).jsonPrimitive.also { require(!it.isString) }.long.also {
    require(it in 1..limit)
}

private fun checkTarget(target: String, user: String) {
    require(target.startsWith('@') && ':' in target && localName.matches(target.substringBefore(':').drop(1)))
    require(target.substringAfter(':') == user.substringAfter(':') && target != user)
}

private fun JsonObject.entry(user: String, start: Long, extra: Set<String> = emptySet(), listing: Boolean = false): EnrolRow {
    val state = EnrolState.entries.single { it.name.lowercase() == text("state") }
    val hasLogin = listing && state in setOf(EnrolState.Issued, EnrolState.Admitted)
    val fields = setOf("ref", "user", "state", "action", "remaining_ms") + extra
    val purpose = EnrolPurpose.entries.single { it.wire == text("action") }
    val targetDevice = if (purpose == EnrolPurpose.Logout) text("target_device").also { require(matrixDeviceId.matches(it)) } else null
    require(keys == when {
        hasLogin -> fields + "login"
        targetDevice != null -> fields + "target_device"
        else -> fields
    })
    val target = text("user")
    require(id.matches(text("ref")))
    checkTarget(target, user)
    if (purpose.requiresApply) {
        require(state !in setOf(EnrolState.Created, EnrolState.Issued, EnrolState.Admitted))
    } else {
        require(state != EnrolState.Applied)
    }
    val status = if (hasLogin) text("login").also { require(it in progress) } else null
    return EnrolRow(text("ref"), target, state, start + ms("remaining_ms"), status, purpose, targetDevice)
}

@JvmOverloads
fun decodeEnrolInbox(
    body: String,
    user: String,
    device: String,
    start: Long,
    approval: MatrixApproval = MatrixApproval.Independent,
): EnrolInbox {
    val obj = Json.parseToJsonElement(body).jsonObject
    val base = setOf("user", "device", "grant", "role", "requested_by", "from_device", "remaining_ms", "entries")
    require(obj.keys - "recovery_users" - "lock_actions" - "logout_devices" - "incomplete_sessions" == base)
    require(obj.text("user") == user && obj.text("device") == device && id.matches(obj.text("grant")))
    val creator = obj.text("requested_by")
    val origin = obj.text("from_device")
    require(creator.matches(Regex("@[a-z0-9._=/+-]+:[!-~]+")) && creator.substringAfter(':') == user.substringAfter(':'))
    require(origin.matches(Regex("[!-~]{1,128}")))
    val review = when (obj.text("role")) {
        "review" -> true
        "create" -> false
        else -> error("Unknown role")
    }
    require(if (review) creator != user else creator == user && origin == device)
    require(!review || approval == MatrixApproval.Independent)
    val rows = obj.getValue("entries").jsonArray.map { it.jsonObject.entry(user, start, listing = true) }
    require(rows.size <= 24 && rows.distinctBy { it.ref }.size == rows.size && rows.none { it.user == creator })
    fun accounts(fieldName: String) = obj[fieldName]?.let { field ->
        require(!review && field.jsonArray.size <= 24)
        field.jsonArray.map {
            require(it.jsonPrimitive.isString)
            it.jsonPrimitive.content.also { target -> checkTarget(target, user) }
        }.also { require(it.distinct().size == it.size) }
    }.orEmpty()
    val targets = accounts("recovery_users")
    val locks = obj["lock_actions"]?.jsonObject?.let { actions ->
        require(!review && actions.size <= 24)
        actions.mapValues { (target, _) ->
            checkTarget(target, user)
            when (actions.text(target)) {
                "lock" -> EnrolPurpose.Lock
                "unlock" -> EnrolPurpose.Unlock
                else -> error("Invalid account action")
            }
        }
    }.orEmpty()
    require(targets.none { locks[it] == EnrolPurpose.Unlock })
    val devices = obj["logout_devices"]?.jsonObject?.let { byUser ->
        require(!review && byUser.size <= 24)
        byUser.mapValues { (target, value) ->
            require(locks[target] == EnrolPurpose.Unlock)
            val entries = value.jsonObject
            require(entries.size in 1..24)
            entries.keys.associateWith { key ->
                require(matrixDeviceId.matches(key))
                entries.text(key).also { require(id.matches(it)) }
            }
        }.also { require(it.values.sumOf { entries -> entries.size } <= 24) }
    }.orEmpty()
    val incomplete = accounts("incomplete_sessions")
    if ("incomplete_sessions" in obj) {
        require("lock_actions" in obj && incomplete.isNotEmpty() && incomplete.size + locks.size <= 24)
        require(incomplete.none { it in locks || it in targets })
    }
    return EnrolInbox(
        user, device, review, creator, origin, obj.text("grant"), start + obj.ms("remaining_ms", 300000), rows, targets, locks, devices, incomplete, approval,
    )
}

fun decodeEnrolReply(body: String, user: String, device: String, start: Long, cmd: EnrolCommand): EnrolReply {
    val obj = Json.parseToJsonElement(body).jsonObject
    val box = cmd.box
    require(user == box.account && device == box.loginDevice)
    val review = cmd.action == EnrolAction.Review
    val create = cmd.action == EnrolAction.Issue
    val extras = when {
        review -> setOf("confirmation", "requested_by", "device").let { if (cmd.purpose.requiresApply) it else it + "login_ms" }
        create -> setOf("login_token", "login_ms")
        else -> emptySet()
    }
    val row = obj.entry(user, start, extras)
    require(row.user == cmd.user && row.purpose == cmd.purpose && row.targetDevice == cmd.targetDevice && (cmd.row == null || cmd.row.ref == row.ref))
    require(row.state == when (cmd.action) {
        EnrolAction.Prepare, EnrolAction.Recover, EnrolAction.Lock, EnrolAction.Unlock, EnrolAction.Logout, EnrolAction.Review -> EnrolState.Pending
        EnrolAction.Apply -> EnrolState.Applied
        EnrolAction.Approve -> EnrolState.Approved
        EnrolAction.Issue -> EnrolState.Issued
        EnrolAction.Cancel -> EnrolState.Cancelled
    })
    if (review) {
        require(obj.text("requested_by") == box.creator && obj.text("device") == box.device)
        val lifetime = if (row.purpose.requiresApply) null else obj.ms("login_ms")
        return EnrolReply(row, proof = obj.text("confirmation").also { require(id.matches(it)) }, lifetime = lifetime)
    }
    if (create) {
        val token = obj.text("login_token").also { require(it.matches(Regex("[!-~]{16,256}"))) }
        return EnrolReply(row, code = token, until = start + obj.ms("login_ms"))
    }
    return EnrolReply(row)
}
