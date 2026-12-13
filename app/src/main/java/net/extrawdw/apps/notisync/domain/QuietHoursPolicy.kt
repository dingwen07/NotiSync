package net.extrawdw.apps.notisync.domain

import net.extrawdw.apps.notisync.data.AppConfigRepository
import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.apps.notisync.data.QuietHoursDirection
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

/** The source stamps outgoing captures. Each receiver can additionally quiet its own presentation. */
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
        return when (override?.mode) {
            QuietHoursOverrideMode.OFF -> notif
            QuietHoursOverrideMode.CUSTOM -> applyWindows(
                notif, override.windows, QuietHoursDirection.SENDING,
                additional = if (override.includeGlobal) globalWindows() else emptyList(),
            )
            QuietHoursOverrideMode.INHERIT_GLOBAL, null -> applyWindows(notif, globalWindows(), QuietHoursDirection.SENDING)
        }
    }

    /** Only the local renderer sees this copy, including when an iPhone capture is also forwarded. */
    internal fun atReceipt(notif: CapturedNotification): CapturedNotification =
        applyWindows(notif, globalWindows(), QuietHoursDirection.RECEIVING)

    private fun applyWindows(
        notif: CapturedNotification,
        windows: List<QuietHoursWindow>,
        direction: QuietHoursDirection,
        additional: List<QuietHoursWindow> = emptyList(),
    ): CapturedNotification {
        if (notif.quietDelivery || (windows.isEmpty() && additional.isEmpty())) return notif
        val at = localTime()
        fun matches(window: QuietHoursWindow) =
            (window.direction == direction || window.direction == QuietHoursDirection.BOTH) && window.isActive(at)
        return if (windows.any(::matches) || additional.any(::matches)) notif.copy(quietDelivery = true) else notif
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

    internal fun suppresses(local: CapturedNotification): Boolean =
        local.quietDelivery && behavior() == QuietDeliveryBehavior.SUPPRESS
}

private const val IOS_PLATFORM = "ios"
internal val IOS_PLATFORMS = setOf(IOS_PLATFORM)
