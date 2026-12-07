/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.di

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Multibinds
import io.element.android.features.androidtoolbox.api.AndroidToolbox
import io.element.android.features.androidtoolbox.impl.AndroidToolTargets
import io.element.android.features.androidtoolbox.impl.GoEChargerNetwork
import io.element.android.features.androidtoolbox.impl.ToolboxCalendars
import io.element.android.features.androidtoolbox.impl.ToolboxMediaSessions
import io.element.android.features.callnative.api.NativeCallScreenHost
import io.element.android.features.enterprise.api.AppStartupHook
import io.element.android.features.enterprise.api.EnterpriseService
import io.element.android.features.lockscreen.api.LockScreenEntryPoint
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.features.migration.api.MigrationEntryPoint
import io.element.android.features.rageshake.api.reporter.BugReporter
import io.element.android.libraries.core.meta.BuildMeta
import io.element.android.libraries.designsystem.utils.snackbar.SnackbarDispatcher
import io.element.android.libraries.di.identifiers.SentrySdkDsn
import io.element.android.libraries.featureflag.api.FeatureFlagService
import io.element.android.libraries.matrix.api.platform.InitPlatformService
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.push.api.push.AssistantNodePushHandler
import io.element.android.libraries.matrix.api.tracing.TracingService
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.push.api.notifications.bubbles.ConversationBubbleService
import io.element.android.libraries.push.api.notifications.conversations.NotificationConversationService
import io.element.android.libraries.push.impl.intent.IntentProvider
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.element.android.services.analytics.api.AnalyticsService
import io.element.android.x.assistant.AssistantChatCapability
import io.element.android.x.assistant.AssistantNodeCoordinator
import io.element.android.x.assistant.AssistantToolSurface
import io.element.android.x.assistant.AssistantVoiceController

@ContributesTo(AppScope::class)
interface AppBindings {
    fun snackbarDispatcher(): SnackbarDispatcher

    fun tracingService(): TracingService

    fun platformService(): InitPlatformService

    fun bugReporter(): BugReporter

    fun lockScreenService(): LockScreenService

    fun preferencesStore(): AppPreferencesStore
    fun sessionStore(): SessionStore
    fun intentProvider(): IntentProvider
    fun assistantVoiceController(): AssistantVoiceController
    fun assistantChatCapability(): AssistantChatCapability
    fun assistantNodeCoordinator(): AssistantNodeCoordinator
    fun assistantToolSurface(): AssistantToolSurface
    fun androidToolbox(): AndroidToolbox
    fun androidToolTargets(): AndroidToolTargets
    fun toolboxCalendars(): ToolboxCalendars
    fun toolboxMediaSessions(): ToolboxMediaSessions
    fun toolboxGoECharger(): GoEChargerNetwork
    fun matrixClientProvider(): MatrixClientProvider
    fun conversationBubbleService(): ConversationBubbleService
    fun notificationConversationService(): NotificationConversationService

    fun migrationEntryPoint(): MigrationEntryPoint

    fun lockScreenEntryPoint(): LockScreenEntryPoint

    fun analyticsService(): AnalyticsService

    fun enterpriseService(): EnterpriseService

    fun featureFlagService(): FeatureFlagService

    fun buildMeta(): BuildMeta

    /** For `ElementXApplication`, which the native call screen asks for its host. */
    fun nativeCallScreenHost(): NativeCallScreenHost

    fun sentrySdkDsn(): SentrySdkDsn?

    @Multibinds(allowEmpty = true)
    fun assistantNodePushHandlers(): Set<AssistantNodePushHandler>

    @Multibinds(allowEmpty = true)
    fun appStartupHooks(): Set<AppStartupHook>
}
