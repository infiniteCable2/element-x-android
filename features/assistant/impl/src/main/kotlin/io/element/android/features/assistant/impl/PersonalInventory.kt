// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.text.Normalizer

internal const val LIST_INVENTORY = "device.inventory.list"
internal const val UPDATE_INVENTORY = "device.inventory.update"

internal data class Site(val id: String, val name: String, val editable: Boolean, val canArrange: Boolean = false)
internal data class SiteRoom(val id: String, val siteId: String, val name: String)
internal enum class AgentGrant(val wireName: String) {
    Read("read"),
    Control("control"),
    Observe("observe"),
    Guide("guide"),
}

internal enum class StatusPath(val wireName: String) {
    Stationary("stationary"),
    Mobile("mobile"),
    Unavailable("unavailable"),
}

internal sealed interface InventoryItem {
    val agentGrants: Set<AgentGrant>?
    val id: String
    val name: String
    val kind: String
    val provider: String
    val siteId: String?
    val roomId: String?
    val room: String?
}

internal data class DeviceOffer(
    override val id: String,
    override val name: String,
    override val kind: String,
    override val provider: String,
    override val siteId: String? = null,
    override val agentGrants: Set<AgentGrant>? = null,
    override val roomId: String? = null,
    override val room: String? = null,
) : InventoryItem

internal data class PersonalDevice(
    override val id: String,
    override val name: String,
    override val kind: String,
    override val provider: String,
    val editable: Boolean,
    override val siteId: String? = null,
    override val roomId: String? = null,
    override val room: String? = null,
    val placementPending: Boolean = false,
    override val agentGrants: Set<AgentGrant>? = null,
    val statusPath: StatusPath? = null,
    val canArrange: Boolean = false,
) : InventoryItem

internal data class PersonalInventory(
    val revision: String,
    val canManage: Boolean,
    val sites: List<Site>,
    val rooms: List<SiteRoom>,
    val devices: List<PersonalDevice>,
    val offers: List<DeviceOffer> = emptyList(),
    private val acceptOnly: Boolean = false,
) {
    val canAccept: Boolean get() = canManage || acceptOnly

    private val bySite = sites.associateBy { it.id }
    private val byRoom = rooms.associateBy { it.id }
    private val duplicateSites = sites.ambiguousNames(Site::name, Site::id)
    private val duplicateRooms = rooms.groupBy(SiteRoom::siteId).mapValues { (_, rows) ->
        rows.ambiguousNames(SiteRoom::name, SiteRoom::id)
    }
    private val duplicateDevices = (devices + offers).ambiguousNames(InventoryItem::name, InventoryItem::id)

    fun display(site: Site, vararg reserved: String): String {
        val key = site.name.nameKey()
        return site.name.label(site.id, key in duplicateSites || reserved.any { it.nameKey() == key })
    }

    fun display(room: SiteRoom, noRoom: String): String {
        val key = room.name.nameKey()
        return room.name.label(room.id, key in duplicateRooms[room.siteId].orEmpty() || key == noRoom.nameKey())
    }

    fun display(device: InventoryItem) = device.name.label(device.id, device.name.nameKey() in duplicateDevices)

    fun canEdit(site: Site) = canManage && site.editable
    fun canArrangeAt(site: Site) = canEdit(site) || acceptOnly && site.canArrange
    fun canMove(device: PersonalDevice) = canManage && device.editable ||
        acceptOnly && device.canArrange && site(device.siteId)?.canArrange == true
    fun site(id: String?) = bySite[id]
    fun room(id: String?) = byRoom[id]
    fun emptySite(id: String) = rooms.none { it.siteId == id } && devices.none { it.siteId == id } && offers.none { it.siteId == id }
    private fun InventoryItem.uses(target: SiteRoom) = roomId == target.id ||
        roomId == null && siteId == target.siteId && room?.nameKey() == target.name.nameKey()

    fun hasOffer(target: SiteRoom) = offers.any { it.uses(target) }
    fun hasLegacyDevice(target: SiteRoom) = devices.any { it.roomId == null && it.uses(target) }
    fun hasFixedDevice(target: SiteRoom) = devices.any { it.uses(target) && !canMove(it) }
    fun emptyRoom(target: SiteRoom) = !hasOffer(target) && devices.none { it.uses(target) }
}

// Compare like the gateway, while keeping the original spelling in the editor and on the wire.
internal fun String.nameKey(): String = Normalizer.normalize(this, Normalizer.Form.NFC).lowercase()

// Include possible display labels so a literal "House · s1" cannot imitate a disambiguated choice.
private fun <T> List<T>.ambiguousNames(name: (T) -> String, id: (T) -> String): Set<String> {
    val labels = flatMap {
        val key = name(it).nameKey()
        listOf(key, "$key · ${id(it)}")
    }
    return labels.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
}

private fun String.label(id: String, ambiguous: Boolean) = if (ambiguous) "$this · $id" else this

private val unsafe = Regex("""[\p{Cc}\p{Zl}\p{Zp}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]""")
private val invalidName = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")

internal fun validInventoryName(value: String) =
    value.trim().length in 1..48 && !invalidName.containsMatchIn(value) && "\${" !in value

internal fun JsonObject.inventoryText(key: String, limit: Int = 64): String {
    val value = getValue(key) as JsonPrimitive
    require(value.isString && value.content.isNotBlank() && value.content.length <= limit && !unsafe.containsMatchIn(value.content))
    return value.content
}

internal fun JsonObject.inventoryFlag(key: String) = when (this[key]) {
    JsonPrimitive(true) -> true
    JsonPrimitive(false) -> false
    else -> error("Invalid inventory flag")
}

private fun JsonObject.optional(key: String) = if (key in this) inventoryText(key) else null

// Only a complete, recognised list describes the configured grants. An empty list explicitly means none.
private fun JsonObject.statusPath(): StatusPath? {
    val value = this["statusPath"] as? JsonPrimitive ?: return null
    return StatusPath.entries.firstOrNull { value.isString && it.wireName == value.content }
}

internal fun JsonObject.agentGrants(): Set<AgentGrant>? {
    val raw = this["agentGrants"] as? JsonArray ?: return null
    if (raw.size > AgentGrant.entries.size) return null
    val grants = mutableSetOf<AgentGrant>()
    for (entry in raw) {
        if (entry !is JsonPrimitive || !entry.isString) return null
        val grant = AgentGrant.entries.firstOrNull { it.wireName == entry.content } ?: return null
        if (!grants.add(grant)) return null
    }
    return grants
}

/** Do not expose a partial page or mix revisions, profiles or rights. */
internal suspend fun AssistantOperatorSession.readInventory(): PersonalInventory {
    val operator = operatorId
    val editing = UPDATE_INVENTORY in methods
    check(!operator.isNullOrBlank() && LIST_INVENTORY in methods)
    val sites = linkedMapOf<String, Site>()
    val rooms = linkedMapOf<String, SiteRoom>()
    val devices = linkedMapOf<String, PersonalDevice>()
    val offers = linkedMapOf<String, DeviceOffer>()
    var revision: String? = null
    var manager: Boolean? = null
    var acceptOnly = false
    var offset = 0
    repeat(128) {
        val page = request(LIST_INVENTORY, buildJsonObject {
            if (offset > 0) {
                put("offset", offset)
                put("revision", requireNotNull(revision))
            }
        }) as JsonObject
        // The revision covers the stock. Bind every reply to the operator and its inventory methods too.
        check(operatorId == operator && LIST_INVENTORY in methods && (UPDATE_INVENTORY in methods) == editing)
        val version = page.inventoryText("revision")
        require(version.matches(Regex("[0-9a-fA-F]{64}")))
        val allowed = page.inventoryFlag("canManage")
        val limited = "canAccept" in page && page.inventoryFlag("canAccept")
        require(!limited || !allowed)
        require(revision == null || revision == version && manager == allowed && acceptOnly == limited)
        acceptOnly = limited
        revision = version
        manager = allowed
        for (row in page.getValue("sites") as JsonArray) {
            require(rooms.isEmpty() && devices.isEmpty() && offers.isEmpty() && row is JsonObject)
            val site = Site(
                row.inventoryText("id"), row.inventoryText("name", 48), row.inventoryFlag("editable"),
                canArrange = "canArrange" in row && row.inventoryFlag("canArrange"),
            )
            require(!site.canArrange || limited)
            require(!limited || !site.editable)
            require(sites.put(site.id, site) == null)
        }
        for (row in page.getValue("rooms") as JsonArray) {
            require(devices.isEmpty() && offers.isEmpty() && row is JsonObject)
            val room = SiteRoom(row.inventoryText("id"), row.inventoryText("siteId"), row.inventoryText("name", 48))
            require(room.siteId in sites && rooms.put(room.id, room) == null)
        }
        for (row in page.getValue("devices") as JsonArray) {
            require(offers.isEmpty() && row is JsonObject)
            val device = PersonalDevice(
                row.inventoryText("id"), row.inventoryText("name", 256), row.inventoryText("kind"), row.inventoryText("provider", 128), row.inventoryFlag("editable"),
                row.optional("siteId"), row.optional("roomId"), if ("room" in row) row.inventoryText("room", 256) else null,
                placementPending = "placementPending" in row && row.inventoryFlag("placementPending"),
                agentGrants = row.agentGrants(),
                statusPath = row.statusPath(),
                canArrange = "canArrange" in row && row.inventoryFlag("canArrange"),
            )
            require(!limited || !device.editable)
            require(!device.canArrange || limited && sites[device.siteId]?.canArrange == true)
            require(device.siteId == null || device.siteId in sites)
            require(device.roomId == null || device.siteId != null && rooms[device.roomId]?.siteId == device.siteId)
            require(devices.put(device.id, device) == null)
        }
        val canManage = allowed && editing
        val canAcceptOnly = limited && editing
        if ("offers" in page) {
            for (row in page.getValue("offers") as JsonArray) {
                require((canManage || canAcceptOnly) && row is JsonObject)
                val offer = DeviceOffer(
                    row.inventoryText("id"), row.inventoryText("name", 256), row.inventoryText("kind"), row.inventoryText("provider", 128), row.optional("siteId"),
                    agentGrants = row.agentGrants(),
                    roomId = row.optional("roomId"),
                    room = if ("room" in row) row.inventoryText("room", 48) else null,
                )
                require(offer.siteId == null || offer.siteId in sites)
                if (offer.roomId != null) {
                    require(offer.room == null && offer.siteId != null && rooms[offer.roomId]?.siteId == offer.siteId)
                } else if (offer.room != null) {
                    require(rooms.values.any { it.siteId == offer.siteId && it.name == offer.room })
                }
                require(offer.id !in devices && offers.put(offer.id, offer) == null)
            }
        }
        val count = sites.size + rooms.size + devices.size + offers.size
        require(count <= 10_000)
        if (offset > 0) require(count > offset)
        if ("nextOffset" !in page) {
            return PersonalInventory(
                version, canManage, sites.values.toList(), rooms.values.toList(), devices.values.toList(), offers.values.toList(),
                acceptOnly = canAcceptOnly,
            )
        }
        val next = page.getValue("nextOffset") as JsonPrimitive
        // The gateway counts all four collections together. Never skip or repeat rows.
        require(count > 0 && !next.isString && next.intOrNull == count)
        offset = count
    }
    error("Too many inventory pages")
}

internal sealed interface InventoryEdit {
    data class Accept(val id: String) : InventoryEdit
    data class CreateSite(val name: String) : InventoryEdit
    data class RenameSite(val id: String, val name: String) : InventoryEdit
    data class RemoveSite(val id: String) : InventoryEdit
    data class CreateRoom(val site: String, val name: String) : InventoryEdit
    data class RenameRoom(val id: String, val name: String) : InventoryEdit
    data class RemoveRoom(val id: String) : InventoryEdit
    data class Move(val id: String, val site: String?, val room: String?) : InventoryEdit
}

internal fun PersonalInventory.parameters(edit: InventoryEdit) = buildJsonObject {
    require(canAccept)
    put("revision", revision)
    fun name(value: String) {
        require(validInventoryName(value))
        put("name", value.trim())
    }
    fun checkSite(id: String) = require(site(id)?.let(::canArrangeAt) == true)
    fun checkRoom(id: String) = requireNotNull(room(id)).also { checkSite(it.siteId) }
    when (edit) {
        is InventoryEdit.Accept -> {
            require(offers.singleOrNull { it.id == edit.id } != null && devices.none { it.id == edit.id })
            put("action", "device.accept")
            put("deviceId", edit.id)
        }
        is InventoryEdit.CreateSite -> {
            require(canManage)
            put("action", "site.create")
            name(edit.name)
        }
        is InventoryEdit.RenameSite -> {
            require(canManage)
            checkSite(edit.id)
            put("action", "site.rename")
            put("siteId", edit.id)
            name(edit.name)
        }
        is InventoryEdit.RemoveSite -> {
            require(canManage)
            checkSite(edit.id)
            require(emptySite(edit.id))
            put("action", "site.remove")
            put("siteId", edit.id)
        }
        is InventoryEdit.CreateRoom -> {
            checkSite(edit.site)
            put("action", "room.create")
            put("siteId", edit.site)
            name(edit.name)
        }
        is InventoryEdit.RenameRoom -> {
            val target = checkRoom(edit.id)
            require(!hasOffer(target) && !hasLegacyDevice(target) && !hasFixedDevice(target))
            put("action", "room.rename")
            put("roomId", edit.id)
            name(edit.name)
        }
        is InventoryEdit.RemoveRoom -> {
            require(emptyRoom(checkRoom(edit.id)))
            put("action", "room.remove")
            put("roomId", edit.id)
        }
        is InventoryEdit.Move -> {
            require(canMove(devices.single { it.id == edit.id }))
            require(canManage || edit.site != null)
            put("action", "device.move")
            put("deviceId", edit.id)
            if (edit.site != null) {
                checkSite(edit.site)
                put("siteId", edit.site)
            }
            if (edit.room != null) {
                require(checkRoom(edit.room).siteId == edit.site)
                put("roomId", edit.room)
            }
        }
    }
}
