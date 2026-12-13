import Foundation

/// Codable mirror of a `PrivateAssetRef` (the CBOR DTO isn't `Codable`). Lets the NSE hand the app the
/// full reference for a delivered icon so the app can fetch + decrypt it later for the Inbox, and lets the
/// Inbox row persist that reference to render an Android-origin launcher icon (no public App Store URL).
nonisolated struct AssetRefSnapshot: Codable, Sendable {
    var role: String
    var assetHash: String
    var mimeType: String
    var sizeBytes: Int
    var sourceClientId: String
    var assetId: String
    var assetKey: Data
    var suite: String

    init(_ r: PrivateAssetRef) {
        role = r.role.rawValue; assetHash = r.assetHash; mimeType = r.mimeType; sizeBytes = r.sizeBytes
        sourceClientId = r.sourceClientId; assetId = r.assetId; assetKey = r.assetKey; suite = r.suite
    }

    var ref: PrivateAssetRef {
        PrivateAssetRef(role: AssetRole(rawValue: role) ?? .APP_ICON, assetHash: assetHash, mimeType: mimeType,
                        sizeBytes: sizeBytes, sourceClientId: sourceClientId, assetId: assetId,
                        assetKey: assetKey, suite: suite)
    }
}

/// The extension can acknowledge an alert, including one suppressed by a local filter, before
/// the app sees it. The app imports this snapshot into its private Inbox by message ID.
nonisolated struct PendingInboxItem: Codable, Sendable {
    var messageId: String
    var identifier: String
    var deliveryMode: String
    var sourceClientId: String
    var sourceKey: String
    var packageName: String
    var iosBundleId: String?
    var appLabel: String
    var title: String?
    var body: String?
    var subtitle: String?
    var originDeviceName: String?
    var originDeviceId: String?
    var originPlatform: String?
    var channelId: String?
    var channelName: String?
    var category: String
    var importance: String
    var postTime: Int64
    var isClearable: Bool?  // Missing in snapshots queued before dismissal tracking.
    var icon: AssetRefSnapshot?

    init(from n: CapturedNotification, messageId: String, identifier: String, deliveryMode: String) {
        self.messageId = messageId
        self.identifier = identifier
        self.deliveryMode = deliveryMode
        sourceClientId = n.sourceClientId
        sourceKey = n.sourceKey
        packageName = n.packageName
        iosBundleId = n.iosBundleId
        appLabel = n.appLabel
        title = n.title
        body = n.bigText ?? n.text
        subtitle = n.subText
        originDeviceName = n.originDeviceName
        originDeviceId = n.originDeviceId
        originPlatform = n.originPlatform.rawValue
        channelId = n.channelId
        channelName = n.channelName
        category = n.category.rawValue
        importance = n.importance.rawValue
        postTime = n.postTime
        isClearable = n.isClearable
        icon = (n.appIcon ?? n.largeIcon).map(AssetRefSnapshot.init)
    }

    /// Rebuild the slice of the captured notification the Inbox upsert needs (icon ref preserved).
    var capturedNotification: CapturedNotification {
        CapturedNotification(
            sourceClientId: sourceClientId, sourceKey: sourceKey, packageName: packageName, appLabel: appLabel,
            title: title, text: body, subText: subtitle,
            category: MirrorCategory(rawValue: category) ?? .NONE,
            importance: MirrorImportance(rawValue: importance) ?? .DEFAULT,
            postTime: postTime, isClearable: isClearable,
            channelId: channelId, channelName: channelName, appIcon: icon?.ref,
            originPlatform: originPlatform.flatMap(OriginPlatform.init(rawValue:)) ?? .ANDROID_LOCAL,
            originDeviceName: originDeviceName, iosBundleId: iosBundleId, originDeviceId: originDeviceId)
    }
}
