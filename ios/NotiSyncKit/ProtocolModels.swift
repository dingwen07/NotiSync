import Foundation

// Swift-facing adapters for the KMP :protocol DTOs. The iOS app keeps native structs at its internal
// boundaries, while ProtocolCodec converts them to/from the shared Kotlin types for all wire encoding.
// KMP `ClientId`/`GroupId` are represented as plain String inside Swift app models.

nonisolated enum CipherSuite {
    static let current = "NS2"
}

// MARK: - Enums (serialize to CBOR as their Kotlin name)

nonisolated enum MessageType: String, Sendable { case NOTIFICATION, DISMISSAL, DATA_SYNC, ACTION }
nonisolated enum Urgency: String, Sendable { case HIGH, NORMAL }
nonisolated enum Purpose: String, CaseIterable, Sendable { case ENVELOPE_SIGN, REQUEST_AUTH, HPKE_SEAL
    static let allRawValues: [String] = allCases.map(\.rawValue)
}
nonisolated enum AssetRole: String, Sendable { case LARGE_ICON, BIG_PICTURE, AVATAR, INLINE_IMAGE, APP_ICON }
nonisolated enum NotificationStyle: String, Sendable { case DEFAULT, BIG_TEXT, BIG_PICTURE, MESSAGING, INBOX }
nonisolated enum MirrorImportance: String, Sendable { case MIN, LOW, DEFAULT, HIGH, NONE }
nonisolated enum MirrorCategory: String, Sendable {
    case MESSAGE, EMAIL, CALL, ALARM, EVENT, REMINDER, SOCIAL, PROGRESS
    case TRANSPORT, SERVICE, STATUS, ERROR, NAVIGATION, NONE
}
nonisolated enum OriginPlatform: String, Sendable { case ANDROID_LOCAL, IOS_ANCS }
nonisolated enum TrustStatus: String, Sendable { case PENDING_TRUST, TRUSTED, PENDING_REVOKE, REVOKED }
nonisolated enum DataSyncKind: String, Sendable {
    case ASSET, PROFILE, TRUST, CARD, FILTER, NOTIFICATION, RUN, SCREEN_MIRRORING, OPENPGP_SIGN
    case SSH_AGENT, HOTSPOT
}
nonisolated enum AssetSyncKind: String, Sendable { case ASSET_MISSING, ASSET_READY }
nonisolated enum ScreenMirrorAction: String, Sendable { case REQUEST, STATUS, CANCEL, END }
nonisolated enum ScreenMirrorCodec: String, Sendable { case H264, H265, AV1 }
nonisolated enum ScreenMirrorStatus: String, Sendable {
    case CONNECTING, READY, UNAUTHORIZED, EXPIRED, BUSY, SHIZUKU_UNAVAILABLE
    case CODEC_UNAVAILABLE, CODEC_START_FAILED, TRANSPORT_FAILED, ENDED
    case VIRTUAL_DISPLAY_UNAUTHORIZED
}
nonisolated enum Capability: String, Codable, Sendable {
    case CAPTURE, DISPLAY, DISMISS_SYNC, PROVIDE_ASSETS, BACKGROUND_WAKE, FOREGROUND_CONNECTION
    case CAPABILITY_ROUTING_V1, PUSH_FILTERING, DISPLAY_NOTIFICATION_UPDATES
    case DISPLAY_ANDROID_GROUP_SUMMARIES, PUBLISH_RUNS, RECEIVE_RUNS
    case SCREEN_MIRROR_SOURCE_V1, SCREEN_MIRROR_CONTROL_V1, SCREEN_MIRROR_CLIPBOARD_TEXT_V1
    case SCREEN_MIRROR_ENCODER_H264_HW, SCREEN_MIRROR_ENCODER_H265_HW, SCREEN_MIRROR_ENCODER_AV1_HW
    case SCREEN_MIRROR_VIDEO_VISIBILITY_V1
    case SCREEN_MIRROR_BROKER_RELAY_V1
    case SCREEN_VIRTUAL_DISPLAY_V1
    case SSH_KEY_PROVIDER_V1, SSH_AGENT_V1
    case HOTSPOT_PROVIDER_V1, HOTSPOT_CONTROL_V1
}

nonisolated enum TransportType: String, Sendable { case FCM, WEBSOCKET, APNS, WEBPUSH }

nonisolated enum RouteEnvironment: String, CaseIterable, Identifiable, Sendable {
    case PRODUCTION, DEVELOPMENT
    public var id: String { rawValue }
}

nonisolated enum SignedType {
    static let clientCard = "client-card"
    static let routeClaim = "route-claim"
    static let keyEpoch = "key-epoch"
}

nonisolated enum AttestationType {
    static let none = "none"
    static let playIntegrity = "playIntegrity"
    static let firebaseAppCheck = "firebaseAppCheck"
    static let appleAppAttest = "appleAppAttest"
}

// MARK: - CBOR wire DTOs

nonisolated struct PerRecipientKey: Sendable {
    var recipientId: String
    var sealedDek: Data
    var recipientEpoch: Int = 0
}

nonisolated struct Envelope: Sendable {
    var v: Int = 1
    var suite: String = CipherSuite.current
    var typ: MessageType
    var signerId: String
    var signerEpoch: Int = 0
    var messageId: String
    var seq: Int64
    var createdAt: Int64
    var bodyCiphertext: Data
    var recipients: [PerRecipientKey]
    var sig: Data = Data()

    func recipientIds() -> [String] { recipients.map(\.recipientId) }
    func recipientEpochs() -> [Int] { recipients.map(\.recipientEpoch) }
}

nonisolated struct EnvelopeAuth: Sendable {
    var v: Int
    var suite: String
    var typ: MessageType
    var signerId: String
    var signerEpoch: Int
    var messageId: String
    var seq: Int64
    var createdAt: Int64
    var bodyCiphertextSha256: Data
    var recipientIds: [String]
    var recipientEpochs: [Int]
}

nonisolated struct AssetAad: Sendable {
    var suite: String
    var sourceClientId: String
    var assetId: String
    var mimeType: String
    var sizeBytes: Int
    var role: AssetRole
}

nonisolated struct SignedBlob: Sendable {
    var typ: String
    var suite: String = CipherSuite.current
    var signerId: String
    var payload: Data
    var sig: Data
}

nonisolated struct ClientKeyEpoch: Sendable {
    var suite: String = CipherSuite.current
    var clientId: String
    var identityPublicKey: Data       // X.509 SPKI, EC P-256; empty when stripped for QR
    var epoch: Int
    var operationalSigningKey: Data   // X.509 SPKI, EC P-256
    var hpkePublicKey: Data           // raw 32-byte X25519
    var purposes: [Purpose]
    var notBefore: Int64
    var notAfter: Int64
    var minEpoch: Int
}

nonisolated struct RouteCapabilities: Sendable {
    var inlinePayloadLimitBytes: Int
    var canWake: Bool = true
    var canDeliverInline: Bool = true
    var supportsCollapse: Bool = false
}

nonisolated struct RouteClaim: Sendable {
    var suite: String = CipherSuite.current
    var clientId: String
    var transport: TransportType
    var environment: RouteEnvironment
    var routeRef: String
    var capabilities: RouteCapabilities
    var epoch: Int
    var issuedAt: Int64
}

nonisolated struct DismissEvent: Sendable {
    var sourceClientId: String
    var sourceKey: String
    var dismissedAt: Int64
}

/// One mirrorable action button of a `CapturedNotification`. `index` is origin-scoped (the position in
/// the origin's raw action array / the ANCS ActionID) and is echoed back verbatim in `ActionEvent`.
nonisolated struct NotificationAction: Sendable {
    var index: Int
    var title: String
    /// True when the action accepts free-form text — rendered as a `UNTextInputNotificationAction`.
    var remoteInput: Bool = false
    /// Placeholder for the text field (Android RemoteInput label), when the producer sent one.
    var remoteInputLabel: String?
    /// Android `Notification.Action.SEMANTIC_ACTION_*` constant (0 = none). Rendering hint only.
    var semanticAction: Int = 0
    /// Origin hint that performing this opens UI *there* (not on this device).
    var showsUserInterface: Bool = false
    /// Optional replay-safe generation issued by the origin.
    var actionGeneration: Int64?
    /// Opaque capability echoed only when the user performs this action.
    var actionToken: String?
}

nonisolated enum ActionKind: String, Sendable {
    /// Pressed one of the mirrored action buttons.
    case PERFORM
    /// Tapped the notification body — the origin fires its content intent.
    case TAP
}

/// The body of a `MessageType.ACTION` envelope: the user acted on a mirrored notification and the
/// origin should replay it on the real one. Always unicast to `sourceClientId` — the only peer that
/// can perform it. iOS only ever SENDS these (it never captures, so it is never the origin).
nonisolated struct ActionEvent: Sendable {
    var sourceClientId: String
    var sourceKey: String
    var kind: ActionKind
    /// The pressed action's `NotificationAction.index` — PERFORM only.
    var actionIndex: Int = 0
    /// The pressed action's mirrored title, echoed back so the origin can verify the action row
    /// hasn't shifted since capture.
    var actionTitle: String?
    /// Free-form reply text for a remote-input action.
    var remoteInputText: String?
    var actedAt: Int64
    var actionGeneration: Int64?
    var actionToken: String?
}

nonisolated struct ConversationMessage: Sendable {
    var sender: String?
    var text: String
    var timestamp: Int64
    var avatar: PrivateAssetRef?
    var dataMimeType: String?
    var data: PrivateAssetRef?
}

nonisolated struct PrivateAssetRef: Sendable {
    var role: AssetRole
    var assetHash: String
    var mimeType: String
    var sizeBytes: Int
    var sourceClientId: String
    var assetId: String
    var assetKey: Data
    var suite: String = CipherSuite.current
}

/// The normalized notification body (decoded from a NOTIFICATION envelope). We decode the fields the
/// iOS mirror renders; unknown fields are ignored (CBOR decode is tolerant), matching kotlinx semantics.
/// In particular, Android promoted-ongoing `liveUpdate` metadata is intentionally not represented here.
nonisolated struct CapturedNotification: Sendable {
    var sourceClientId: String
    var sourceKey: String
    var packageName: String
    var appLabel: String
    var largeIcon: PrivateAssetRef?
    var bigPicture: PrivateAssetRef?
    var title: String?
    var text: String?
    var bigText: String?
    var subText: String?
    var style: NotificationStyle = .DEFAULT
    var conversationTitle: String?
    var isGroupConversation: Bool = false
    var messages: [ConversationMessage] = []
    var category: MirrorCategory = .NONE
    var importance: MirrorImportance = .DEFAULT
    var postTime: Int64
    var groupKey: String?
    var isGroupSummary: Bool = false
    var isOngoing: Bool = false
    /// Effective permission to sync a dismissal, including the shared live-call guard.
    /// Only older notification-extension handoffs lack this information.
    var isClearable: Bool? = true
    var sensitiveRedacted: Bool = false
    var channelId: String?
    var channelName: String?
    var channelGroupId: String?
    var channelGroupName: String?
    /// Source channel-level importance/mute. When present it overrides the per-notification `importance`
    /// for the alerting decision (mirrors Android `importanceOf` = `channelImportance ?: importance`).
    var channelImportance: MirrorImportance?
    var shouldVibrate: Bool = false
    var isConversation: Bool = false
    var shortcutId: String?
    var conversationId: String?
    var parentChannelId: String?
    var appIcon: PrivateAssetRef?
    var originPlatform: OriginPlatform = .ANDROID_LOCAL
    var originDeviceName: String?
    var iosBundleId: String?
    /// Stable id of the originating device for a bridged capture — lets the consumer group per origin.
    var originDeviceId: String?
    /// The source's per-post `FLAG_ONLY_ALERT_ONCE` intent: an update to this key should not re-alert while
    /// it is still showing (e.g. a messaging app attaching an inline image to a message it already alerted).
    /// iOS uses it to keep MessagingStyle updates passive once a mirror for the source key is already showing.
    var onlyAlertOnce: Bool = false
    /// Mirrorable action buttons, in origin display order (empty from an older producer).
    var actions: [NotificationAction] = []
    /// True when the origin can open this notification's UI on request (tap-to-open-on-origin: an
    /// `ActionKind.TAP` event). False for ANCS bridges and old producers.
    var hasContentIntent: Bool = false
    /// Prompt transport update hint. iOS only demotes these to passive best effort; it does not advertise
    /// PUSH_FILTERING or DISPLAY_NOTIFICATION_UPDATES until true pre-display filtering/update support exists.
    var silentUpdate: Bool = false
    /// Record in Inbox/Activity without posting to Notification Center.
    var quietDelivery: Bool = false

    /// The importance that drives alerting: the source channel's importance if present, else the
    /// per-notification importance (mirrors Android `importanceOf`).
    var effectiveImportance: MirrorImportance { channelImportance ?? importance }
}

nonisolated struct AssetSyncItem: Sendable {
    var assetHash: String
    var assetId: String?
    var ref: PrivateAssetRef?
}

nonisolated struct AssetSync: Sendable {
    var kind: AssetSyncKind
    var items: [AssetSyncItem]
}

nonisolated struct TrustTableEntry: Sendable {
    var clientId: String
    var status: TrustStatus
    var updatedAt: Int64
    var keyAvailable: Bool
    var ownDevice: Bool = true
    var epoch: Int = 0
}

nonisolated struct TrustTable: Sendable {
    var entries: [TrustTableEntry]
}

nonisolated struct ProfileUpdate: Sendable {
    var clientId: String
    var displayName: String
    var platform: String
    var capabilities: [Capability]
    var updatedAt: Int64
}

nonisolated struct ClientCard: Sendable {
    var suite: String = CipherSuite.current
    var clientId: String
    var identityPublicKey: Data
    var displayName: String
    var platform: String
    var capabilities: [Capability]
    var createdAt: Int64
}

/// Tolerate ordinary cross-device clock drift, but never let a far-future card pin profile LWW indefinitely.
nonisolated enum ClientCardFreshness {
    static let maximumFutureSkewMillis: Int64 = 5 * 60 * 1_000

    static func accepts(createdAt: Int64, now: Int64) -> Bool {
        let (limit, overflow) = now.addingReportingOverflow(maximumFutureSkewMillis)
        return createdAt <= (overflow ? Int64.max : limit)
    }
}

nonisolated struct CardDelivery: Sendable {
    var clientId: String
    var card: SignedBlob?
    var epochBlob: SignedBlob?
}

/// One suppression rule a client asks a source peer to apply to deliveries bound for the requester.
/// Mirrors the source-side filter keys: capture origin, app, and (Android only) channel.
nonisolated struct NotificationFilterRule: Sendable {
    var originPlatform: OriginPlatform
    /// Android package name (ANDROID_LOCAL) or iOS bundle id (IOS_ANCS); nil = whole origin (device-level).
    var appId: String?
    /// Channel within `appId` (ANDROID_LOCAL only); nil = all channels of the app.
    var channelId: String?
}

/// A full snapshot of the suppression rules a requester asks a source peer to apply to its deliveries.
/// Carried over `DataSyncKind.FILTER`; the receiver replaces the requester's prior filter (LWW on
/// `updatedAt`). The iOS client emits these from its local NotificationFilterStore; it never applies an
/// inbound one (its NSE already filters locally).
nonisolated struct FilterSync: Sendable {
    var rules: [NotificationFilterRule]
    var updatedAt: Int64
}

/// One authenticated screen-session listener address carried inside the encrypted rendezvous request.
nonisolated struct ScreenMirrorConnectionCandidate: Sendable {
    var kind: String
    var host: String?
    var port: Int?
    var serviceName: String?
    var interfaceName: String?

    static let lanTCP = "LAN_TCP"
    static let dnsSD = "DNS_SD"
    static let brokerRelay = "BROKER_RELAY"
}

/// Authenticated participant role for one broker screen-Relay channel.
nonisolated enum ScreenRelayRole: String, Codable, Sendable {
    case requester = "REQUESTER"
    case source = "SOURCE"
}

/// The independent Relay video and control channels. Keeping them separate prevents control input
/// from queueing behind video frames.
nonisolated enum ScreenRelayChannel: String, Codable, Sendable {
    case video = "VIDEO"
    case control = "CONTROL"
}

/// First application frame after the broker WebSocket nonce challenge succeeds.
nonisolated struct ScreenRelayJoin: Codable, Sendable {
    var relayId: String
    var requesterPeerId: String
    var sourcePeerId: String
    var role: ScreenRelayRole
    var channel: ScreenRelayChannel
    var expiresAt: Int64

    /// The broker accepts exactly 32 Base64URL ASCII bytes, not Unicode letters/digits.
    static func isRelayIdByte(_ byte: UInt8) -> Bool {
        switch byte {
        case 65...90, 97...122, 48...57, 45, 95: true // A-Z, a-z, 0-9, -, _
        default: false
        }
    }
}

/// Broker registration and Relay-video flow-control signal.
nonisolated struct ScreenRelaySignal: Codable, Sendable {
    var kind: String
    var detail: String?
    var sequence: Int64?
    var deliveredBytes: Int64?

    init(kind: String, detail: String? = nil, sequence: Int64? = nil, deliveredBytes: Int64? = nil) {
        self.kind = kind
        self.detail = detail
        self.sequence = sequence
        self.deliveredBytes = deliveredBytes
    }
}

nonisolated enum ScreenRelaySignalKind {
    static let registered = "registered"
    static let videoAck = "video_ack"
    static let videoCongested = "video_congested"
}

nonisolated struct ScreenVirtualDisplay: Equatable, Sendable {
    var width: Int
    var height: Int
    var densityDpi: Int
    var launchKind: String = "HOME"
    var packageName: String?
    var notificationKey: String?

    var hasValidSize: Bool {
        (240...4096).contains(width) && (240...4096).contains(height) &&
            width * height <= 8_388_608 && (120...640).contains(densityDpi)
    }
}

/// Physical requests use v1; virtual-display requests use v2. Secrets appear only on REQUEST.
nonisolated struct ScreenMirrorSync: Sendable {
    var action: ScreenMirrorAction
    var protocolVersion: Int = 1
    var sessionId: String
    var requesterPeerId: String
    var sourcePeerId: String
    var issuedAt: Int64
    var expiresAt: Int64?
    var routingToken: Data?
    var masterPsk: Data?
    var codec: ScreenMirrorCodec?
    var requestControl: Bool = false
    var requestClipboard: Bool = false
    var maxDimension: Int?
    var maxFps: Int?
    var videoBitrateBps: Int?
    var candidates: [ScreenMirrorConnectionCandidate] = []
    var status: ScreenMirrorStatus?
    var detail: String?
    var virtualDisplay: ScreenVirtualDisplay?
}

nonisolated struct DataSync: Sendable {
    var kind: DataSyncKind
    var asset: AssetSync?
    var profile: ProfileUpdate?
    var trust: TrustTable?
    var card: CardDelivery?
    var filter: FilterSync?
    var screenMirror: ScreenMirrorSync?
    var sshAgent: SshAgentSync?
    var hotspot: HotspotSync?
}

// MARK: - JSON control-plane DTOs (Decodable; the broker's REST layer)

nonisolated struct HealthResponse: Decodable, Sendable {
    var status: String
    var version: String
}

nonisolated struct VerificationStatusResponse: Decodable, Sendable {
    var version: String
    var playIntegrityRequired: Bool
    var verified: Bool
    var clientId: String?
    var expiresAt: Int64?
    var powDifficulty: Int
    var acceptedAttestationMethods: [String]

    enum CodingKeys: String, CodingKey {
        case version, playIntegrityRequired, verified, clientId, expiresAt, powDifficulty, acceptedAttestationMethods
    }

    init(version: String, playIntegrityRequired: Bool, verified: Bool, clientId: String?, expiresAt: Int64?,
         powDifficulty: Int, acceptedAttestationMethods: [String]) {
        self.version = version
        self.playIntegrityRequired = playIntegrityRequired
        self.verified = verified
        self.clientId = clientId
        self.expiresAt = expiresAt
        self.powDifficulty = powDifficulty
        self.acceptedAttestationMethods = acceptedAttestationMethods
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = (try? c.decode(String.self, forKey: .version)) ?? "?"
        playIntegrityRequired = (try? c.decode(Bool.self, forKey: .playIntegrityRequired)) ?? false
        verified = (try? c.decode(Bool.self, forKey: .verified)) ?? false
        clientId = try? c.decodeIfPresent(String.self, forKey: .clientId)
        expiresAt = try? c.decodeIfPresent(Int64.self, forKey: .expiresAt)
        powDifficulty = (try? c.decode(Int.self, forKey: .powDifficulty)) ?? 0
        acceptedAttestationMethods = (try? c.decode([String].self, forKey: .acceptedAttestationMethods)) ?? []
    }
}

nonisolated struct IntegrityVerificationResponse: Decodable, Sendable {
    var token: String
    var tokenType: String
    var clientId: String
    var expiresAt: Int64

    enum CodingKeys: String, CodingKey { case token, tokenType, clientId, expiresAt }
    init(token: String, tokenType: String, clientId: String, expiresAt: Int64) {
        self.token = token
        self.tokenType = tokenType
        self.clientId = clientId
        self.expiresAt = expiresAt
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        token = try c.decode(String.self, forKey: .token)
        tokenType = (try? c.decode(String.self, forKey: .tokenType)) ?? "Bearer"
        clientId = try c.decode(String.self, forKey: .clientId)
        expiresAt = try c.decode(Int64.self, forKey: .expiresAt)
    }
}

nonisolated struct RelayPendingResponse: Decodable, Sendable {
    var messageIds: [String]
    init(messageIds: [String]) {
        self.messageIds = messageIds
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        messageIds = (try? c.decode([String].self, forKey: .messageIds)) ?? []
    }
    enum CodingKeys: String, CodingKey { case messageIds }
}

nonisolated struct WsChallenge: Decodable, Sendable { var nonce: String }

nonisolated struct WsMessage: Codable, Sendable {
    var kind: String
    var envelopeB64: String?
    var messageId: String?
}

nonisolated enum WsKind {
    static let deliver = "deliver", ack = "ack", ping = "ping", pong = "pong"
}
