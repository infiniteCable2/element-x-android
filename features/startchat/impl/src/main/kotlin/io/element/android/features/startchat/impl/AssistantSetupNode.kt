// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.startchat.impl

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.bumble.appyx.core.modality.BuildContext
import com.bumble.appyx.core.node.Node
import com.bumble.appyx.core.plugin.Plugin
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedInject
import io.element.android.annotations.ContributesNode
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.assistant.impl.AssistantSetupContent
import io.element.android.features.startchat.impl.root.CreateRoomActionButton
import io.element.android.libraries.architecture.callback
import io.element.android.libraries.designsystem.components.button.BackButton
import io.element.android.libraries.designsystem.icons.CompoundDrawables
import io.element.android.libraries.designsystem.theme.components.Scaffold
import io.element.android.libraries.designsystem.theme.components.TopAppBar
import io.element.android.libraries.di.SessionScope
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId

@ContributesNode(SessionScope::class)
@AssistedInject
class AssistantSetupNode(
    @Assisted buildContext: BuildContext,
    @Assisted plugins: List<Plugin>,
    private val client: MatrixClient,
    private val setup: AssistantSetupContent,
) : Node(buildContext, plugins = plugins) {
    interface Actions : Plugin {
        val connecting: Boolean
        val room: RoomId?
        fun search()
        fun connect()
        fun open(id: RoomId)
    }

    private val actions: Actions = callback()

    @Composable
    override fun View(modifier: Modifier) {
        if (actions.connecting) {
            setup.Connect(client, actions.room, this::navigateUp, actions::open)
        } else {
            AssistantAddView(this::navigateUp, actions::search, actions::connect, modifier)
        }
    }
}

@Composable
internal fun AssistantAddView(close: () -> Unit, search: () -> Unit, connect: () -> Unit, modifier: Modifier = Modifier) {
    Scaffold(modifier = modifier, topBar = {
        TopAppBar(titleStr = stringResource(R.string.screen_assistant_add), navigationIcon = {
            BackButton(imageVector = CompoundIcons.Close(), onClick = close)
        })
    }) { padding ->
        Column(Modifier.padding(padding)) {
            CreateRoomActionButton(CompoundDrawables.ic_compound_chat_new, stringResource(R.string.screen_assistant_start), search)
            CreateRoomActionButton(CompoundDrawables.ic_compound_link, stringResource(R.string.screen_assistant_connect), connect)
        }
    }
}

@io.element.android.libraries.designsystem.preview.PreviewsDayNight
@Composable
private fun AssistantAddPreview() = io.element.android.libraries.designsystem.preview.ElementPreview {
    AssistantAddView({}, {}, {})
}
