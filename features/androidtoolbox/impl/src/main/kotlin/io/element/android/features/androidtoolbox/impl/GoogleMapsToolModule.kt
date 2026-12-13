/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

@ContributesIntoSet(AppScope::class)
class GoogleMapsToolModule : AndroidToolModule {
    override val capability = AndroidToolCapabilities.MAPS
    override val definitions = listOf(
        AndroidToolDefinition(
            "maps.search",
            "Search places",
            parameters("query", mapOf("query" to string(), "placeId" to string())),
            enabledWithLegacyGroup = true,
            activityLabel = R.string.screen_assistant_toolbox_maps_search,
        ),
        AndroidToolDefinition(
            "maps.directions",
            "Route preview",
            routeParameters(directionModes),
            enabledWithLegacyGroup = true,
            activityLabel = R.string.screen_assistant_toolbox_maps_directions,
        ),
        AndroidToolDefinition(
            "maps.navigate",
            "Nav handoff; may preview",
            routeParameters(navigationModes),
            enabledWithLegacyGroup = true,
            activityLabel = R.string.screen_tool_activity_maps_navigate,
        ),
        AndroidToolDefinition(
            "maps.show",
            "Open map",
            parameters(null, mapOf(
                "center" to coordinates(),
                "zoom" to number(0, 21, integer = true),
                "basemap" to choice(baseMaps),
                "layer" to choice(layers),
            )),
            activityLabel = R.string.screen_assistant_toolbox_maps_show,
        ),
        AndroidToolDefinition(
            "maps.street_view",
            "Street View",
            parameters(null, mapOf(
                "viewpoint" to coordinates(),
                "panoramaId" to string(),
                "heading" to number(-180, 360),
                "pitch" to number(-90, 90),
                "fov" to number(10, 100),
            )),
            activityLabel = R.string.screen_assistant_toolbox_maps_street_view,
        ),
        AndroidToolDefinition(
            "maps.shortlist",
            "Place shortlist",
            parameters("placeIds", mapOf("placeIds" to array(string(), 20))),
            activityLabel = R.string.screen_assistant_toolbox_maps_shortlist,
        ),
    ).map { it.copy(supportsAppHandoff = true) }

    override fun isAvailable(launcher: AndroidToolLauncher): Boolean = launcher.isAppAvailable(MAPS_PACKAGE)

    override suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String>,
    ): AndroidToolResult {
        val definition = definitions.find { it.command == command } ?: return invalid("Unsupported Maps command.")
        if (params.keys.any { it !in (definition.parameters["properties"] as JsonObject) }) return invalid("Unexpected Maps parameters.")
        val query = linkedMapOf("api" to "1")
        val path = when (command) {
            "maps.search" -> {
                query["query"] = params.text("query") ?: return invalid("A non-empty query is required.")
                if ("placeId" in params) query["query_place_id"] = params.text("placeId") ?: return invalid("Invalid place ID.")
                "search/"
            }
            "maps.directions", "maps.navigate" -> {
                val navigate = command == "maps.navigate"
                route(query, params, navigate)?.let { return invalid(it) }
                "dir/"
            }
            "maps.show" -> {
                query["map_action"] = "map"
                if ("center" in params) query["center"] = params.coordinate("center") ?: return invalid("Invalid map center.")
                if ("zoom" in params) query["zoom"] = params.number("zoom", 0..21, integer = true) ?: return invalid("Invalid map zoom.")
                if ("basemap" in params) query["basemap"] = params.choice("basemap", baseMaps) ?: return invalid("Unsupported base map.")
                if ("layer" in params) query["layer"] = params.choice("layer", layers) ?: return invalid("Unsupported map layer.")
                "@"
            }
            "maps.street_view" -> {
                if ("viewpoint" !in params && "panoramaId" !in params) return invalid("A viewpoint or panorama ID is required.")
                query["map_action"] = "pano"
                if ("viewpoint" in params) query["viewpoint"] = params.coordinate("viewpoint") ?: return invalid("Invalid Street View viewpoint.")
                if ("panoramaId" in params) query["pano"] = params.text("panoramaId") ?: return invalid("Invalid panorama ID.")
                for ((field, range) in panoramaRanges) {
                    if (field in params) query[field] = params.number(field, range) ?: return invalid("Invalid Street View $field.")
                }
                "@"
            }
            "maps.shortlist" -> {
                val ids = params.textList("placeIds", 20) ?: return invalid("Provide between 1 and 20 valid place IDs.")
                if (ids.any { ',' in it }) return invalid("A place ID cannot contain a comma.")
                query["map_action"] = "shortlist"
                query["place_ids"] = ids.joinToString(",")
                "@"
            }
            else -> error("Maps command is missing its handler")
        }
        val uri = "https://www.google.com/maps/$path?" + query.entries.joinToString("&") { (key, text) -> "$key=${encode(text)}" }
        if (uri.length > 2_048) return invalid("The Maps request exceeds the supported URL length.")
        return launcher.submit(AndroidAppLaunch(MAPS_PACKAGE, uri))
    }

    private fun route(query: MutableMap<String, String>, params: JsonObject, navigate: Boolean): String? {
        query["destination"] = params.text("destination") ?: return "A non-empty destination is required."
        if ("placeId" in params) query["destination_place_id"] = params.text("placeId") ?: return "Invalid destination place ID."
        if ("origin" in params) query["origin"] = params.text("origin") ?: return "Invalid route origin."
        if ("originPlaceId" in params) {
            if ("origin" !in params) return "An origin place ID also requires an origin."
            query["origin_place_id"] = params.text("originPlaceId") ?: return "Invalid origin place ID."
        }
        val modes = if (navigate) navigationModes else directionModes
        query["travelmode"] = if ("mode" in params) params.choice("mode", modes) ?: return "Unsupported Maps travel mode." else "driving"
        val waypoints = if ("waypoints" in params) params.textList("waypoints", 9) ?: return "Provide between 1 and 9 valid waypoints." else emptyList()
        if (waypoints.any { '|' in it }) return "A waypoint cannot contain a pipe."
        if (waypoints.isNotEmpty()) query["waypoints"] = waypoints.joinToString("|")
        if ("waypointPlaceIds" in params) {
            val ids = params.textList("waypointPlaceIds", 9) ?: return "Invalid waypoint place IDs."
            if (ids.size != waypoints.size || ids.any { '|' in it }) return "Provide one place ID for each waypoint, in the same order."
            query["waypoint_place_ids"] = ids.joinToString("|")
        }
        if ("avoid" in params) {
            val avoid = params.textList("avoid", avoidOptions.size) ?: return "Invalid route avoidance options."
            if (avoid.any { it !in avoidOptions } || avoid.distinct().size != avoid.size) return "Unsupported or repeated route avoidance option."
            query["avoid"] = avoid.joinToString(",")
        }
        if (navigate) query["dir_action"] = "navigate"
        return null
    }
}

internal const val MAPS_PACKAGE = "com.google.android.apps.maps"
private fun invalid(message: String) = AndroidToolResult.Failure(AndroidToolResult.Reason.INVALID_PARAMS, message)
private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
private val navigationModes = listOf("driving", "walking", "bicycling", "two-wheeler")
private val directionModes = navigationModes + "transit"
private val baseMaps = listOf("roadmap", "satellite", "terrain")
private val layers = listOf("none", "transit", "traffic", "bicycling")
private val avoidOptions = listOf("ferries", "highways", "tolls")
private val panoramaRanges = mapOf("heading" to -180..360, "pitch" to -90..90, "fov" to 10..100)

private fun JsonPrimitive.text(): String? = takeIf { it.isString }?.content?.trim()
    ?.takeIf { it.isNotEmpty() && it.length <= 2_048 && it.none { char -> char.code < 32 || char.code == 127 } }
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.text()
private fun JsonObject.choice(key: String, options: List<String>) = text(key)?.takeIf { it in options }
private fun JsonObject.textList(key: String, max: Int): List<String>? {
    val values = (get(key) as? JsonArray)?.takeIf { it.size in 1..max } ?: return null
    return values.map { (it as? JsonPrimitive)?.text() ?: return null }
}

private fun JsonObject.coordinate(key: String): String? {
    val values = text(key)?.split(',')?.takeIf { it.size == 2 } ?: return null
    val lat = values[0].trim().toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
    val lng = values[1].trim().toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
    return "$lat,$lng"
}

private fun JsonObject.number(key: String, range: IntRange, integer: Boolean = false): String? {
    val param = (get(key) as? JsonPrimitive)?.takeUnless { it.isString } ?: return null
    val value = param.doubleOrNull?.takeIf { it >= range.first && it <= range.last } ?: return null
    return if (integer) value.toInt().takeIf { it.toDouble() == value }?.toString() else value.toString()
}

private fun routeParameters(modes: List<String>): JsonObject {
    // Keep repeated route fields under one local schema to fit the full encrypted Matrix catalog.
    val routeText = buildJsonObject { put("\$ref", "#/\$defs/t") }
    return parameters("destination", mapOf(
        "destination" to routeText,
        "placeId" to routeText,
        "origin" to routeText,
        "originPlaceId" to routeText,
        "mode" to choice(modes, "driving"),
        "waypoints" to array(routeText, 9),
        "waypointPlaceIds" to array(routeText, 9),
        "avoid" to array(choice(avoidOptions), avoidOptions.size),
    ), buildJsonObject { put("t", string()) })
}

private fun parameters(required: String?, properties: Map<String, JsonObject>, definitions: JsonObject? = null) = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    if (required != null) put("required", buildJsonArray { add(JsonPrimitive(required)) })
    put("properties", JsonObject(properties))
    if (definitions != null) put("\$defs", definitions)
}

private fun string(description: String? = null) = buildJsonObject {
    put("type", "string")
    put("minLength", 1)
    put("maxLength", 2_048)
    if (description != null) put("description", description)
}

private fun coordinates() = string("lat,lng")

private fun choice(values: List<String>, default: String? = null) = buildJsonObject {
    put("enum", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
    if (default != null) put("default", default)
}

private fun array(items: JsonObject, max: Int) = buildJsonObject {
    put("type", "array")
    put("items", items)
    put("minItems", 1)
    put("maxItems", max)
}

private fun number(min: Int, max: Int, integer: Boolean = false) = buildJsonObject {
    put("type", if (integer) "integer" else "number")
    put("minimum", min)
    put("maximum", max)
}
