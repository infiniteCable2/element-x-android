/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.timeline.item.event

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.timeline.item.event.CallNotifyContent
import io.element.android.libraries.matrix.impl.fixtures.factories.aRustEventTimelineItem
import io.element.android.libraries.matrix.impl.fixtures.factories.anEventTimelineItemDebugInfo
import io.element.android.libraries.matrix.impl.fixtures.fakes.FakeFfiLazyTimelineItemProvider
import org.junit.Test
import org.matrix.rustcomponents.sdk.TimelineItemContent

class AssistantCallTimelineMappingTest {
    @Test
    fun `only a supported explicit assistant marker classifies an RTC notification`() {
        val marker = """"io.openclaw.conversation":{"version":1,"purpose":"assistant-voice","request_id":"test-attempt"}"""
        assertThat(map("""{"content":{$marker}}""").isAssistantCall).isTrue()
        assertThat(map("""{"content":{}}""").isAssistantCall).isFalse()
        assertThat(map("""{"content":{${marker.replace("\"version\":1", "\"version\":2")}}}""").isAssistantCall).isFalse()
        assertThat(map("{").isAssistantCall).isFalse()
        assertThat(map(null).isAssistantCall).isFalse()
    }

    private fun map(originalJson: String?): CallNotifyContent = EventTimelineItemMapper().map(
        aRustEventTimelineItem(
            content = TimelineItemContent.RtcNotification(
                callIntent = "audio",
                declinedBy = emptyList(),
                activeMembers = emptyList(),
                callStartTsMillis = null,
                isJoined = false,
            ),
            lazyProvider = FakeFfiLazyTimelineItemProvider(debugInfo = anEventTimelineItemDebugInfo(originalJson = originalJson)),
        )
    ).content as CallNotifyContent
}
