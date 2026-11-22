/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class GoogleMapsToolModuleTest {
    private val module = GoogleMapsToolModule()
    private val launcher = RecordingAndroidToolLauncher()

    @Test
    fun `search encodes user content as one parameter in the fixed Maps target`() = runTest {
        val text = "Café & dir_action=navigate #東京"
        module.execute("maps.search", params("""{"query":"$text","placeId":"sample_place"}"""), launcher)
        val action = launcher.submissions.single()
        val uri = URI(action.uri)
        assertThat(action.packageName).isEqualTo("com.google.android.apps.maps")
        assertThat(uri.scheme).isEqualTo("https")
        assertThat(uri.host).isEqualTo("www.google.com")
        assertThat(uri.path).isEqualTo("/maps/search/")
        assertThat(uri.fragment).isNull()
        assertThat(uri.parameters()).containsExactly("api", "1", "query", text, "query_place_id", "sample_place")
    }

    @Test
    fun `directions preview and navigation request differ explicitly`() = runTest {
        module.execute("maps.directions", params("""{"destination":"Sample square","mode":"transit"}"""), launcher)
        assertThat(URI(launcher.submissions.last().uri).parameters()).containsExactly(
            "api",
            "1",
            "destination",
            "Sample square",
            "travelmode",
            "transit",
        )
        module.execute("maps.navigate", params("""{"destination":"Sample square","placeId":"place","mode":"walking"}"""), launcher)
        assertThat(URI(launcher.submissions.last().uri).parameters()).containsExactly(
            "api",
            "1",
            "destination",
            "Sample square",
            "destination_place_id",
            "place",
            "travelmode",
            "walking",
            "dir_action",
            "navigate",
        )
        module.execute("maps.navigate", params("""{"destination":"Sample square"}"""), launcher)
        assertThat(URI(launcher.submissions.last().uri).parameters()["travelmode"]).isEqualTo("driving")
    }

    @Test
    fun `a route keeps stop order and place IDs without adding another URL parameter`() = runTest {
        val request = params(
            """
            {
              "origin":"Start", "originPlaceId":"from_id", "destination":"Finish", "placeId":"to_id",
              "waypoints":["Second & dir_action=navigate","First"], "waypointPlaceIds":["second_id","first_id"],
              "mode":"two-wheeler", "avoid":["ferries","tolls"]
            }
            """.trimIndent(),
        )
        module.execute("maps.directions", request, launcher)
        val route = mapOf(
            "api" to "1",
            "destination" to "Finish",
            "destination_place_id" to "to_id",
            "origin" to "Start",
            "origin_place_id" to "from_id",
            "travelmode" to "two-wheeler",
            "waypoints" to "Second & dir_action=navigate|First",
            "waypoint_place_ids" to "second_id|first_id",
            "avoid" to "ferries,tolls",
        )
        assertThat(URI(launcher.submissions.single().uri).parameters()).containsExactlyEntriesIn(route)
        module.execute("maps.navigate", request, launcher)
        assertThat(URI(launcher.submissions.last().uri).parameters()).containsExactlyEntriesIn(route + ("dir_action" to "navigate"))
    }

    @Test
    fun `map views panorama and shortlists are handed off to the installed Maps app`() = runTest {
        module.execute("maps.show", params("""{"center":"48.85,2.29","zoom":12,"basemap":"terrain","layer":"traffic"}"""), launcher)
        module.execute("maps.street_view", params("""{"panoramaId":"sample","heading":-45,"fov":80}"""), launcher)
        module.execute("maps.shortlist", params("""{"placeIds":["sample_1","sample_2"]}"""), launcher)
        val views = launcher.submissions.map { URI(it.uri) }
        assertThat(views.map { it.path }).containsExactly("/maps/@", "/maps/@", "/maps/@")
        assertThat(views[0].parameters()).containsExactlyEntriesIn(
            mapOf(
                "api" to "1",
                "map_action" to "map",
                "center" to "48.85,2.29",
                "zoom" to "12",
                "basemap" to "terrain",
                "layer" to "traffic",
            ),
        )
        assertThat(views[1].parameters()).containsExactly("api", "1", "map_action", "pano", "pano", "sample", "heading", "-45.0", "fov", "80.0")
        assertThat(views[2].parameters()).containsExactly("api", "1", "map_action", "shortlist", "place_ids", "sample_1,sample_2")
    }

    @Test
    fun `malformed or unsupported parameters never launch an app`() = runTest {
        val invalid = listOf(
            "maps.search" to "{}",
            "maps.search" to """{"query":true}""",
            "maps.search" to """{"query":" "}""",
            "maps.search" to """{"query":"a","mode":"driving"}""",
            "maps.search" to """{"query":"a","package":"other.app"}""",
            "maps.search" to """{"query":"a","placeId":null}""",
            "maps.search" to """{"query":"a\nb"}""",
            "maps.navigate" to """{"destination":"a","mode":"transit"}""",
            "maps.navigate" to """{"destination":"a","mode":1}""",
            "maps.navigate" to """{"destination":"a","mode":"flying"}""",
            "maps.navigate" to """{"destination":"a","originPlaceId":"x"}""",
            "maps.directions" to """{"destination":"a","waypoints":["a|b"]}""",
            "maps.directions" to """{"destination":"a","waypoints":["a","b"],"waypointPlaceIds":["one"]}""",
            "maps.directions" to """{"destination":"a","waypointPlaceIds":["one"]}""",
            "maps.directions" to """{"destination":"a","avoid":["tolls","tolls"]}""",
            "maps.show" to """{"center":"90.001,0"}""",
            "maps.show" to """{"zoom":1.5}""",
            "maps.street_view" to """{"fov":30}""",
            "maps.street_view" to """{"viewpoint":"1,2","pitch":91}""",
            "maps.shortlist" to """{"placeIds":["a,b"]}""",
            "other.command" to """{"destination":"a"}""",
        )
        for ((command, json) in invalid) {
            assertThat(module.execute(command, params(json), launcher)).isInstanceOf(AndroidToolResult.Failure::class.java)
        }
        assertThat(launcher.submissions).isEmpty()
    }

    @Test
    fun `encoded URL length is bounded and failures are passed through`() = runTest {
        val result = module.execute("maps.search", params("""{"query":"${"é".repeat(500)}"}"""), launcher)
        assertThat((result as AndroidToolResult.Failure).reason).isEqualTo(AndroidToolResult.Reason.INVALID_PARAMS)
        assertThat(launcher.submissions).isEmpty()
        launcher.result = AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, "Unavailable")
        assertThat(module.execute("maps.search", params("""{"query":"sample"}"""), launcher)).isEqualTo(launcher.result)
    }

    private fun params(json: String) = Json.parseToJsonElement(json) as JsonObject
    private fun URI.parameters() = rawQuery.split('&').associate {
        val (key, value) = it.split('=', limit = 2)
        key to URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    }
}
