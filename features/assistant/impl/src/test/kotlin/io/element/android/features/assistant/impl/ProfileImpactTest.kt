/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w320dp-h640dp")
class ProfileImpactTest : RobolectricTest() {
    private val agent = ManagementDirectory.Agent("work", "Test", "demo/model", "agent")
    private val details = """
        {"agent":{"kind":"agent","id":"work","origin":"agent","name":"Test","model":"demo/model"},
        "sole":false,"system":true,"talk":false,"roles":1,"wildcardRoles":1,
        "profiles":3,"pendingProfiles":1,"suspendedProfiles":1,"routes":2,"setup":1,
        "configuration":{"nameMatches":true,"modelMatches":true},
        "storage":{"auth":true,"sessions":false},
        "execution":{"policies":2,"allowlist":3,"mcpTools":1},
        "extensions":3,"inventory":{"inventories":1,"grants":2,"diagnosticViewers":1},"jobs":{"total":3,"enabled":1},"sessions":null,"operations":0,"enrollments":2}
    """.trimIndent()
    private val member = ManagementDirectory.Person("p1", "Robin", false, false, false, "reader", "reader", "assigned", false, listOf("main"), 0, 123)
    private val enrollment = """{"invitations":0,"applications":0,"approvals":0,"sponsored":1}"""
    private val jobs = """{"owned":4,"enabled":2,"incoming":1,"unassigned":0}"""
    private val configuration = """{"inventories":1,"sites":2,"managedSites":1,"devices":3,"offers":2,"privateReaders":1,"diagnosticViewers":2,"setup":4,"providerBindings":5}"""
    private val example = """{"profileId":"p1","updatedAt":123,"channels":1,"reservations":1,"deviceLinks":2,"issued":1,"connections":null,"enrollment":$enrollment,"jobs":$jobs,"configuration":$configuration}"""

    private class Link(vararg val responses: String) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_IMPACT)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(responses[requests.size]).also {
            check(method == MANAGEMENT_IMPACT)
            requests.add(parameters)
        }
    }

    private val pendingId = "personal-" + "a".repeat(32)
    private val pending = AgentReceipt(AgentProposal("Test", pendingId), AgentReceipt.State.Unconfirmed)
    private val pendingStatus = """
        {"status":"unconfirmed","agentId":"$pendingId","role":"$pendingId","name":"Test","scopes":["operator.read"],"toolsEnabled":false}
    """.trimIndent()
    private val directoryRow = """{"kind":"agent","id":"$pendingId","origin":"agent","name":"Test","model":"demo/model"}"""
    private val otherRow = directoryRow.replace(pendingId, "another")
    private val reviewMethods = listOf(PERSONAL_AGENT, MANAGEMENT_DIRECTORY, MANAGEMENT_IMPACT)

    private inner class ReviewLink(
        val status: String = pendingStatus,
        val rows: String = "$otherRow,$directoryRow",
        val impact: String = details.replace("\"work\"", "\"$pendingId\""),
    ) : AssistantOperatorSession {
        override var methods = reviewMethods.toSet()
        val calls = mutableListOf<String>()
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(
            when (method) {
                PERSONAL_AGENT -> {
                    check(parameters.toString() == """{"operation":"status"}""")
                    status
                }
                MANAGEMENT_DIRECTORY -> {
                    check(parameters.isEmpty())
                    """{"entries":[$rows]}"""
                }
                MANAGEMENT_IMPACT -> {
                    check(parameters.toString() == """{"agentId":"$pendingId"}""")
                    impact
                }
                else -> error("Unexpected method")
            }
        ).also { calls.add(method) }
    }

    @Test
    fun checksUnconfirmedAgentByIdWithoutRepeatingSetupOrAssigning() = runTest {
        val link = ReviewLink()
        val (directory, impact) = checkNotNull(PersonalAgentSetup(link).inspect(pending))
        assertThat(directory.agents).hasSize(2)
        assertThat(impact.agent).isEqualTo(agent.copy(id = pendingId))
        assertThat(link.calls).isEqualTo(reviewMethods)
        val missing = ReviewLink(rows = otherRow)
        assertThat(PersonalAgentSetup(missing).inspect(pending)).isNull()
        assertThat(missing.calls).isEqualTo(reviewMethods.take(2))
        val changed = ReviewLink(status = pendingStatus.replace("unconfirmed", "check_config"))
        val flagged = pending.copy(state = AgentReceipt.State.CheckConfig)
        assertThat(PersonalAgentSetup(changed).inspect(flagged)?.second?.agent?.id).isEqualTo(pendingId)
        assertThat(changed.calls).isEqualTo(reviewMethods)
    }

    @Test
    fun rejectsStaleReceiptsMissingMethodsAndChangedAgentDetails() = runTest {
        for (missing in reviewMethods) {
            val link = ReviewLink().apply { methods = methods - missing }
            check(runCatching { PersonalAgentSetup(link).inspect(pending) }.isFailure)
            assertThat(link.calls).isEmpty()
        }
        for (status in listOf(pendingStatus.replace("unconfirmed", "configured"), pendingStatus.replace(pendingId, "personal-" + "b".repeat(32)))) {
            val stale = ReviewLink(status)
            check(runCatching { PersonalAgentSetup(stale).inspect(pending) }.isFailure)
            assertThat(stale.calls).containsExactly(PERSONAL_AGENT)
        }
        val mismatch = ReviewLink(impact = details)
        check(runCatching { PersonalAgentSetup(mismatch).inspect(pending) }.isFailure)
        assertThat(mismatch.calls).isEqualTo(reviewMethods)
    }

    @Test
    fun offersDirectoryCheckOnlyForUnresolvedReceiptsWithAccess() = runAndroidComposeUiTest<ComponentActivity> {
        val state = androidx.compose.runtime.mutableStateOf(pending)
        val enabled = androidx.compose.runtime.mutableStateOf(false)
        var inspected = 0
        setContent {
            ElementTheme {
                Column { AgentResult(state.value, inspect = if (enabled.value) ({ inspected++ }) else null) }
            }
        }
        val button = onNodeWithText("Agent im Verzeichnis prüfen")
        button.assertDoesNotExist()
        runOnIdle { enabled.value = true }
        button.assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(inspected).isEqualTo(1)
            state.value = pending.copy(state = AgentReceipt.State.Configured)
        }
        button.assertDoesNotExist()
    }

    @Test
    fun opensOnlyTheSelectedProfilesPendingInboxAndHidesItAfterApproval() = runAndroidComposeUiTest<ComponentActivity> {
        val other = member.copy(id = "p2", pending = true)
        lateinit var data: ProfileImpact
        runTest { data = readProfileImpact(Link(example), member) }
        val state = androidx.compose.runtime.mutableStateOf(data.copy(person = other))
        val enabled = androidx.compose.runtime.mutableStateOf(true)
        var selected: ManagementDirectory.Person? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(listOf(member, other), emptyList()),
                        inspect = {},
                        impact = state.value,
                        reviewInbox = if (enabled.value) { person -> selected = person } else null,
                        reviewLogins = { person -> selected = person },
                    )
                }
            }
        }
        val button = onNodeWithText("Einladungen und Anträge prüfen")
        button.assertDoesNotExist()
        onNodeWithText("Einrichtung offen").performScrollTo().assertIsDisplayed()
        runOnIdle { state.value = state.value.copy(issued = 0, enrollment = ProfileImpact.Enrollment(1, 0, 0, 0)) }
        onNodeWithText("Einladung offen").performScrollTo().assertIsDisplayed()
        onNodeWithText("Gerätezugänge prüfen").assertDoesNotExist()
        button.performScrollTo().performClick()
        runOnIdle {
            assertThat(selected).isEqualTo(other)
            enabled.value = false
        }
        button.assertDoesNotExist()
        runOnIdle {
            state.value = state.value.copy(enrollment = ProfileImpact.Enrollment(0, 1, 0, 0))
            enabled.value = true
        }
        button.performScrollTo().assertIsDisplayed()
        onNodeWithText("Anmeldeantrag offen").performScrollTo().assertIsDisplayed()
        runOnIdle {
            selected = null
            state.value = state.value.copy(enrollment = ProfileImpact.Enrollment(0, 0, 1, 1))
        }
        button.assertDoesNotExist()
        onNodeWithText("Einladung offen").assertDoesNotExist()
        onNodeWithText("Anmeldeantrag offen").assertDoesNotExist()
        onNodeWithText("Bestätigt, Aktivierung steht aus").performScrollTo().assertIsDisplayed()
        onNodeWithText("Gerätezugänge prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(selected).isEqualTo(other) }
    }

    @Test
    fun bindsCountsToTheExactDisplayedAgentAndChecksEveryField() = runTest {
        val link = Link(details)
        val data = readAgentImpact(link, agent)
        assertThat(link.requests.single().toString()).isEqualTo("""{"agentId":"work"}""")
        assertThat(data.operations).isEqualTo(0)
        assertThat(data.storage).isEqualTo(AgentImpact.Storage(true, false))
        assertThat(data.execution).isEqualTo(AgentImpact.Execution(2, 3, 1))
        assertThat(data.sessions).isNull()
        assertThat(data.jobs).isEqualTo(AgentImpact.Jobs(3, 1))
        assertThat(data.extensions).isEqualTo(3)
        assertThat(data.inventory).isEqualTo(AgentImpact.Inventory(1, 2, 1))
        for (invalid in listOf(
            details.replace("work", "other"),
            details.replace("auth\":true", "auth\":\"true\""),
            details.replace("sessions\":false", "sessions\":0"),
            details.replace("\"auth\":true,", ""),
            details.replace("auth\":true", "auth\":true,\"path\":\"private\""),
            details.replace("demo/model", "demo/changed"),
            details.replace("Test", "Renamed"),
            details.replace("true", "1"),
            details.replace("policies\":2", "policies\":0"),
            details.replace("allowlist\":3", "allowlist\":-1"),
            details.replace("mcpTools\":1", "mcpTools\":\"1\""),
            details.replace("mcpTools\":1", "mcpTools\":1,\"pattern\":\"private\""),
            details.replace("operations\":0", "operations\":-1"),
            details.replace("pendingProfiles\":1", "pendingProfiles\":4"),
            details.replace("enabled\":1", "enabled\":5"),
            details.replace("grants\":2", "grants\":2,\"deviceId\":1"),
            details.replace("diagnosticViewers\":1", "diagnosticViewers\":-1"),
            details.replace("extensions\":3", "extensions\":\"3\""),
            details.dropLast(1) + ""","command":"unexpected"}""",
        )) {
            check(runCatching { readAgentImpact(Link(invalid), agent) }.isFailure)
        }
        val denied = Link(details)
        denied.methods = emptySet()
        check(runCatching { readAgentImpact(denied, agent) }.isFailure)
        assertThat(denied.requests).isEmpty()
    }

    @Test
    fun opensDeviceReviewForSuspendedPersonOnly() = runAndroidComposeUiTest<ComponentActivity> {
        val suspended = member.copy(suspended = true)
        val data = readProfileImpact(Link(example), suspended)
        var picked: ManagementDirectory.Person? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(listOf(member.copy(id = "p2"), suspended), emptyList()),
                        inspect = {},
                        impact = data,
                        reviewLogins = { picked = it },
                    )
                }
            }
        }
        onNodeWithText("Gerätezugänge prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(picked).isEqualTo(suspended) }
    }

    @Test
    fun distinguishesUnavailableComparisonAndRejectsOtherData() = runTest {
        val fields = """{"nameMatches":true,"modelMatches":true}"""
        suspend fun inspect(value: String) = readAgentImpact(Link(details.replace(fields, value)), agent).configuration
        assertThat(inspect("null")).isNull()
        assertThat(inspect("\"entry_changed\"")).isEqualTo(AgentImpact.Configuration.EntryChanged)
        assertThat(inspect("\"runtime_changed\"")).isEqualTo(AgentImpact.Configuration.RuntimeChanged)
        assertThat(inspect(fields)).isEqualTo(AgentImpact.Configuration.Comparison(true, true))
        for (invalid in listOf(
            "\"ok\"",
            """{"nameMatches":true,"modelMatches":null}""",
            """{"nameMatches":"true","modelMatches":false}""",
            """{"nameMatches":true,"modelMatches":true,"value":"private"}""",
        )) {
            check(runCatching { inspect(invalid) }.isFailure)
        }
        val external = agent.copy(origin = "external", model = null)
        val data = details.replace("\"origin\":\"agent\"", "\"origin\":\"external\"").replace(",\"model\":\"demo/model\"", "")
        check(runCatching { readAgentImpact(Link(data), external) }.isFailure)
        val projected = data.replace("\"modelMatches\":true", "\"modelMatches\":null")
        assertThat(readAgentImpact(Link(projected), external).configuration).isEqualTo(AgentImpact.Configuration.Comparison(true, null))
    }

    @Test
    fun warnsAboutAnUnappliedModelOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val changed = details.replace("\"modelMatches\":true", "\"modelMatches\":false")
        val summary = readAgentImpact(Link(changed), agent)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentImpactFields(summary) }
            }
        }
        onNodeWithText("Gespeicherte und aktive Konfiguration").assertIsDisplayed()
        onNodeWithText("Stimmt überein", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Weicht ab", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Vor erneutem Speichern den aktuellen Stand prüfen.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun showsKnownBlockerAlongsideAnIncompleteCheckAndClearsBothOnRefresh() = runAndroidComposeUiTest<ComponentActivity> {
        val fields = """{"auth":true,"sessions":false}"""
        val partial = readAgentImpact(Link(details.replace(fields, """{"auth":null,"sessions":true}""")), agent)
        val ready = readAgentImpact(Link(details.replace(fields, """{"auth":false,"sessions":false}""")), agent)
        val state = androidx.compose.runtime.mutableStateOf(partial)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentImpactFields(state.value) }
            }
        }
        val blocked = onNodeWithText("Andere Agenten verwenden die Sitzungsdatenbank", substring = true)
        val unknown = onNodeWithText("Die Speicherzuordnung konnte", substring = true)
        blocked.performScrollTo().assertIsDisplayed()
        unknown.performScrollTo().assertIsDisplayed()
        onNodeWithText("Gemeinsame Zugangsdaten", substring = true).assertDoesNotExist()
        runOnIdle { state.value = ready }
        blocked.assertDoesNotExist()
        unknown.assertDoesNotExist()
    }

    @Test
    fun keepsPartialStorageChecksDistinctFromUnblockedAgents() = runTest {
        val fields = """{"auth":true,"sessions":false}"""
        suspend fun inspect(body: String) = readAgentImpact(Link(details.replace(fields, body)), agent).storage
        assertThat(inspect("""{"auth":null,"sessions":true}""")).isEqualTo(AgentImpact.Storage(null, true))
        assertThat(inspect("""{"auth":false,"sessions":null}""")).isEqualTo(AgentImpact.Storage(false, null))
        assertThat(inspect("""{"auth":false,"sessions":false}""")).isEqualTo(AgentImpact.Storage(false, false))
    }

    @Test
    fun distinguishesUnavailableExecutionRulesFromZero() = runTest {
        val records = """{"policies":2,"allowlist":3,"mcpTools":1}"""
        val empty = """{"policies":0,"allowlist":0,"mcpTools":0}"""
        assertThat(readAgentImpact(Link(details.replace(records, "null")), agent).execution).isNull()
        assertThat(readAgentImpact(Link(details.replace(records, empty)), agent).execution).isEqualTo(AgentImpact.Execution(0, 0, 0))
    }

    @Test
    fun showsAgentImpactAtTheSelectedRowAndLabelsUnknownCounts() = runAndroidComposeUiTest<ComponentActivity> {
        val summary = readAgentImpact(Link(details), agent)
        var picked: ManagementDirectory.Agent? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(emptyList(), listOf(agent, agent.copy(id = "other", name = "Other"))),
                        inspectAgent = { picked = it },
                        agentImpact = summary,
                    )
                }
            }
        }
        onNodeWithText("Gemeinsame Zugangsdaten", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Andere Agenten verwenden die Sitzungsdatenbank", substring = true).assertDoesNotExist()
        onNodeWithText("Zuordnungen für die Gerätediagnose", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Erweiterungen mit direktem Verweis", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Konfigurierter Zugriff").performScrollTo().assertIsDisplayed()
        onNodeWithText("Ausführungsregeln dieses Agenten").performScrollTo().assertIsDisplayed()
        onNodeWithText("Freigaben für MCP-Werkzeuge", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Nicht ermittelbar", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Auch inaktive Zuordnungen", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Details ausblenden").performScrollTo().performClick()
        runOnIdle { assertThat(picked).isEqualTo(agent) }
        onNodeWithText("Abhängigkeiten prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(picked?.id).isEqualTo("other") }
    }

    @Test
    fun sendsOnlyTheRequestedIdAndRevisionAndDistinguishesUnavailableFromZero() = runTest {
        val link = Link(example)
        val impact = readProfileImpact(link, member)
        assertThat(link.requests.single().toString()).isEqualTo("""{"profileId":"p1","updatedAt":123}""")
        assertThat(impact.connections).isNull()
        assertThat(impact.enrollment.sponsored).isEqualTo(1)
        assertThat(impact.jobs).isEqualTo(ProfileImpact.Jobs(4, 2, 1, 0))
        val partial = readProfileImpact(Link(example.replace(jobs, "null").replace("connections\":null", "connections\":0")), member)
        assertThat(partial.jobs).isNull()
        assertThat(partial.connections).isEqualTo(0)
    }

    @Test
    fun distinguishesUnavailableInventoryAndRejectsInjectedDeviceDetails() = runTest {
        val known = readProfileImpact(Link(example), member)
        assertThat(known.configuration).isEqualTo(ProfileImpact.Configuration(1, 2, 1, 3, 2, 1, 2, 4, 5))
        assertThat(readProfileImpact(Link(example.replace(configuration, "null")), member).configuration).isNull()
        for (invalid in listOf(
            configuration.replace("inventories\":1", "inventories\":0"),
            configuration.replace("inventories\":1", "inventories\":2"),
            configuration.replace("setup\":4", "setup\":-1"),
            configuration.replace("diagnosticViewers\":2", "diagnosticViewers\":-1"),
            configuration.dropLast(1) + ""","deviceId":"private"}""",
        )) {
            check(runCatching { readProfileImpact(Link(example.replace(configuration, invalid)), member) }.isFailure)
        }
    }

    @Test
    fun rejectsMixedProfilesStaleRevisionsInconsistentTotalsAndUnrequestedContent() = runTest {
        for ((key, value) in listOf(
            "p1" to "p2",
            "123" to "124",
            "issued\":1" to "issued\":3",
            "enabled\":2" to "enabled\":5",
            "sponsored\":1" to "sponsored\":-1",
            "owned\":4" to "owned\":\"4\"",
            "channels\":1" to "channels\":1,\"text\":\"unexpected\"",
        )) {
            check(runCatching { readProfileImpact(Link(example.replace(key, value)), member) }.isFailure)
        }
        val link = Link(example)
        link.methods = emptySet()
        check(runCatching { readProfileImpact(link, member) }.isFailure)
        assertThat(link.requests).isEmpty()
    }

    private val channel = """{"channelId":"matrix","accountId":"default","senderId":"@member:example.org"}"""
    private fun page(rows: String, missing: Int = 0) =
        """{"profileId":"p1","updatedAt":123,"entries":[$rows],"unresolved":$missing}"""

    @Test
    fun reservedRoutesAreBoundToOnePersonAndNotIncludedByDefault() = runTest {
        val first = readProfileImpact(Link(example), member)
        assertThat(first.personalChannels).isNull()
        val link = Link(page(channel))
        val data = first.withPersonalChannels(link)
        assertThat(link.requests.single()).isEqualTo(Json.parseToJsonElement("""{"profileId":"p1","updatedAt":123,"view":"personalChannels"}"""))
        assertThat(data.personalChannels?.single()?.sender).isEqualTo("@member:example.org")
        assertThat(first.withPersonalChannels(Link(page("", 1))).personalChannels).isEmpty()
        for (bad in listOf(
            page(channel).replace("p1", "p2"), page(channel).replace("123", "124"), page(""), page(channel, 1),
            page(channel.replace("matrix", "gateway")), page(channel.replace("default", "x\u202e")),
            page(channel.replace("senderId", "key")), page(channel.replace("default", "x".repeat(513))),
            page(channel).replace("entries", "extra"), page(channel).replace("unresolved", "next"),
        )) {
            check(runCatching { first.withPersonalChannels(Link(bad)) }.isFailure)
        }
        val noRead = Link(page(channel)).apply { methods = emptySet() }
        check(runCatching { first.withPersonalChannels(noRead) }.isFailure)
        assertThat(noRead.requests).isEmpty()
    }

    @Test
    fun reservedRoutesRequireCompleteAndConsistentPages() = runTest {
        val impact = readProfileImpact(Link(example), member).copy(channels = 3, reservations = 4)
        val next = "46e16f4a-32ed-4e31-b112-601521f1fb75"
        val two = channel.replace("default", "two")
        val first = page("$channel,$two", 1).dropLast(1) + ""","next":"$next"}"""
        val last = page(channel.replace("default", "three"), 1)
        val link = Link(first, last)
        assertThat(impact.withPersonalChannels(link).personalChannels).hasSize(3)
        assertThat(link.requests.last().identifier("after")).isEqualTo(next)
        for (bad in listOf(first, page(channel, 1), page("", 1), last.replace("p1", "p2"), last.replace(":1}", ":0}"))) {
            check(runCatching { impact.withPersonalChannels(Link(first, bad)) }.isFailure)
        }
    }

    @Test
    fun manageDevicesOnlyFromTheExpandedMember() = runAndroidComposeUiTest<ComponentActivity> {
        val first = member.copy(canSuspend = true)
        val second = first.copy(id = "p2")
        lateinit var data: ProfileImpact
        runTest { data = readProfileImpact(Link(example), first) }
        val expanded = androidx.compose.runtime.mutableStateOf<ManagementDirectory.Person?>(null)
        val enabled = androidx.compose.runtime.mutableStateOf(true)
        var picked: ManagementDirectory.Person? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(listOf(first, second), emptyList()),
                        inspect = {},
                        impact = expanded.value?.let { data.copy(person = it) },
                        reviewDevices = if (enabled.value) { person -> picked = person } else null,
                    )
                }
            }
        }
        val entry = "Geräte und Standorte verwalten"
        onNodeWithText(entry).assertDoesNotExist()
        runOnIdle { expanded.value = second }
        onNodeWithText(entry).performScrollTo().performClick()
        runOnIdle {
            assertThat(picked).isSameInstanceAs(second)
            enabled.value = false
        }
        onNodeWithText(entry).assertDoesNotExist()
    }

    @Test
    fun memberDeviceMenuShowsOnlyApplicableActionsAndIdentifiesTheTarget() = runAndroidComposeUiTest<ComponentActivity> {
        val target = MemberRole("reader", "atlas", listOf("operator.read"), ExistingMember("member-two", "Robin", "review"))
        val menu = MemberDeviceMenu(target, setOf(MANAGEMENT_SITES, MANAGEMENT_NODES))
        setContent { ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberDeviceFields(menu) } } }
        onNodeWithText("member-two", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("atlas", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Geräteangebote verwalten").assertDoesNotExist()
        onNodeWithText("Standortrechte verwalten").performScrollTo().assertIsDisplayed()
        onNodeWithText("Nodes verwalten").performScrollTo().performClick()
        runTest { assertThat(menu.select.await()).isEqualTo(MANAGEMENT_NODES) }
    }

    @Test
    fun offersRoleAndReinviteOnlyForTheExpandedEligiblePerson() = runAndroidComposeUiTest<ComponentActivity> {
        val first = member.copy(canSuspend = true)
        val second = first.copy(id = "p2")
        lateinit var data: ProfileImpact
        runTest { data = readProfileImpact(Link(example), first) }
        val selected = androidx.compose.runtime.mutableStateOf<ManagementDirectory.Person?>(null)
        val enabled = androidx.compose.runtime.mutableStateOf(true)
        val calls = mutableListOf<String>()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(listOf(first, second), emptyList()),
                        inspect = {},
                        impact = selected.value?.let { data.copy(person = it) },
                        reviewRole = if (enabled.value) { person -> calls.add("role-" + person.id) } else null,
                        inviteMember = if (enabled.value) { person -> calls.add("invite-" + person.id) } else null,
                    )
                }
            }
        }
        onNodeWithText("Rolle ansehen").assertDoesNotExist()
        onNodeWithText("Diese Person erneut einladen").assertDoesNotExist()
        runOnIdle { selected.value = second }
        onNodeWithText("Rolle ansehen").performScrollTo().performClick()
        onNodeWithText("Diese Person erneut einladen").performScrollTo().performClick()
        runOnIdle {
            assertThat(calls).containsExactly("role-p2", "invite-p2").inOrder()
            enabled.value = false
        }
        onNodeWithText("Rolle ansehen").assertDoesNotExist()
        onNodeWithText("Diese Person erneut einladen").assertDoesNotExist()
    }

    @Test
    fun chatIdentifiersAreShownOnlyOnExplicitReview() = runAndroidComposeUiTest<ComponentActivity> {
        lateinit var data: ProfileImpact
        runTest { data = readProfileImpact(Link(example), member).withPersonalChannels(Link(page(channel))) }
        var selected: ManagementDirectory.Person? = null
        val visible = androidx.compose.runtime.mutableStateOf(false)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(listOf(member), emptyList()),
                        inspect = {},
                        impact = if (visible.value) data else data.copy(personalChannels = null),
                        inspectChannels = {
                            selected = it
                            visible.value = !visible.value
                        },
                    )
                }
            }
        }
        onNodeWithText("@member:example.org").assertDoesNotExist()
        onNodeWithText("Reservierte Chatkennungen anzeigen").performScrollTo().performClick()
        runOnIdle { assertThat(selected).isEqualTo(member) }
        onNodeWithText("@member:example.org").performScrollTo().assertIsDisplayed()
        onNodeWithText("Chatkennungen ausblenden").performScrollTo().performClick()
        onNodeWithText("@member:example.org").assertDoesNotExist()
    }

    @Test
    fun returnsToTheSelectedEntryAfterTheConfirmationReplacesTheList() = runAndroidComposeUiTest<ComponentActivity> {
        lateinit var data: ProfileImpact
        lateinit var agentDetails: AgentImpact
        runTest {
            data = readProfileImpact(Link(example), member).withPersonalChannels(Link(page(channel)))
            agentDetails = readAgentImpact(Link(details), agent)
        }
        val selection = androidx.compose.runtime.mutableStateOf(0)
        val people = List(8) { member.copy(id = "prior$it", name = "Other $it") } + member
        val directory = ManagementDirectory(people, listOf(agent))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (selection.value > 0) {
                        DirectoryFields(
                            directory,
                            inspect = {},
                            impact = when (selection.value) {
                                1 -> data.copy(personalChannels = null)
                                2 -> data
                                else -> null
                            },
                            inspectChannels = {},
                            inspectAgent = {},
                            agentImpact = if (selection.value == 3) agentDetails else null,
                        )
                    }
                }
            }
        }
        for (index in 1..3) {
            runOnIdle { selection.value = index }
            waitForIdle()
            if (index == 3) {
                onNodeWithText("Konfigurierter Zugriff").assertIsDisplayed()
            } else {
                onNodeWithText("Robin").assertIsDisplayed()
                onNodeWithText(if (index == 1) "Reservierte Chatkennungen anzeigen" else "@member:example.org").assertIsDisplayed()
            }
            runOnIdle { selection.value = 0 }
            waitForIdle()
        }
    }

    @Test
    fun showsOnlyTheSelectedPersonAndTheirUnknownConnectionCount() = runAndroidComposeUiTest<ComponentActivity> {
        lateinit var impact: ProfileImpact
        runTest { impact = readProfileImpact(Link(example), member) }
        var selected: ManagementDirectory.Person? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        ManagementDirectory(listOf(member, member.copy(id = "p2", name = "Alex")), emptyList()),
                        inspect = { selected = it },
                        impact = impact,
                    )
                }
            }
        }
        onNodeWithText("Nicht ermittelbar", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Zeitaufträge").performScrollTo().assertIsDisplayed()
        onNodeWithText("Geräte und Standorte").performScrollTo().assertIsDisplayed()
        onNodeWithText("Node-Einrichtungseinträge", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Anbieterbindungen", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Details ausblenden").performScrollTo().performClick()
        runOnIdle { assertThat(selected).isEqualTo(member) }
        onNodeWithText("Zugänge, Geräte und Zeitaufträge prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(selected?.id).isEqualTo("p2") }
    }
}
