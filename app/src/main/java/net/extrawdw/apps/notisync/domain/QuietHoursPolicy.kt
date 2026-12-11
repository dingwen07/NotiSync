package net.extrawdw.apps.notisync.domain

import net.extrawdw.apps.notisync.data.AppConfigRepository
import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.apps.notisync.data.QuietHoursOverride
import net.extrawdw.apps.notisync.data.QuietHoursOverrideMode
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import net.extrawdw.apps.notisync.data.SettingsRepository
import net.extrawdw.notisync.peer.channel.Recipients
import net.extrawdw.notisync.protocol.Capability
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.OriginPlatform
import net.extrawdw.notisync.protocol.Urgency
import java.time.LocalDateTime

/** The source stamps its schedule once. Each receiver applies its own display preference to that stamp. */
class QuietHoursPolicy(
    private val globalWindows: () -> List<QuietHoursWindow> = { emptyList() },
    private val ancsOverride: () -> QuietHoursOverride = { QuietHoursOverride() },
    private val appOverride: (String) -> QuietHoursOverride? = { null },
    private val behavior: () -> QuietDeliveryBehavior = { QuietDeliveryBehavior.SILENT },
    private val localTime: () -> LocalDateTime = LocalDateTime::now,
) {
    constructor(settings: SettingsRepository, apps: AppConfigRepository) : this(
        globalWindows = { settings.globalQuietHours.value },
        ancsOverride = { settings.ancsQuietHours.value },
        appOverride = { apps.configFor(it).quietHours },
        behavior = { settings.quietDeliveryBehavior.value },
    )

    fun atCapture(notif: CapturedNotification): CapturedNotification {
        val override = when (notif.originPlatform) {
            OriginPlatform.ANDROID_LOCAL -> appOverride(notif.packageName)
            OriginPlatform.IOS_ANCS -> ancsOverride()
        }
        val windows = when (override?.mode) {
            QuietHoursOverrideMode.OFF -> return notif
            QuietHoursOverrideMode.CUSTOM -> override.windows
            QuietHoursOverrideMode.INHERIT_GLOBAL, null -> globalWindows()
        }
        if (windows.isEmpty()) return notif
        val at = localTime()
        return if (windows.any { it.isActive(at) }) notif.copy(quietDelivery = true) else notif
    }

    /** Live call updates historically skip iOS. A quiet answer has a background Inbox representation. */
    internal fun allowsIosUpdate(notif: CapturedNotification): Boolean =
        !notif.isCallCapture() || (notif.quietDelivery && notif.isAnsweredCall())

    internal data class Delivery(val recipients: Recipients.OwnMeshFiltered, val urgency: Urgency)

    /** NOTIFICATION can carry a fresh post or a prompt update. Routine DATA_SYNC always stays NORMAL. */
    internal fun deliveries(notif: CapturedNotification, audience: Recipients.OwnMeshFiltered): List<Delivery> {
        if (!notif.quietDelivery) return listOf(Delivery(audience, Urgency.HIGH))
        val answered = notif.isAnsweredCall()
        if (!notif.silentUpdate && !answered) return listOf(Delivery(audience, Urgency.NORMAL))

        // HIGH APNs contains a default-sound fallback even if the encrypted payload requests silence.
        val prompt = audience.copy(
            excludedPlatforms = audience.excludedPlatforms + IOS_PLATFORMS,
            requiredCapabilities = audience.requiredCapabilities + Capability.DISPLAY_NOTIFICATION_UPDATES,
        )
        return buildList {
            add(Delivery(prompt, Urgency.HIGH))
            if (IOS_PLATFORM !in audience.excludedPlatforms) {
                // Inbox-only answers are ordinary notifications. They need no live-update capabilities.
                val inbox = audience.copy(
                    includedPlatforms = IOS_PLATFORMS,
                    requiredCapabilities = if (answered) audience.requiredCapabilities -
                        setOf(Capability.PUSH_FILTERING, Capability.DISPLAY_NOTIFICATION_UPDATES)
                    else audience.requiredCapabilities,
                )
                add(Delivery(inbox, Urgency.NORMAL))
            }
        }
    }

    /** An accepted capture enters the render path only if the receiver permits its presentation. */
    internal inline fun ifDisplayed(
        notif: CapturedNotification,
        renderer: MirrorRenderer,
        display: (quiet: Boolean) -> Unit,
    ) {
        if (notif.quietDelivery && behavior() == QuietDeliveryBehavior.SUPPRESS) {
            // A quiet answer must still stop an existing ringer for the same source and key.
            if (notif.isAnsweredCall()) renderer.clear(notif.sourceClientId, notif.sourceKey, ringingOnly = true)
        } else {
            display(notif.quietDelivery)
        }
    }
}

private const val IOS_PLATFORM = "ios"
internal val IOS_PLATFORMS = setOf(IOS_PLATFORM)
