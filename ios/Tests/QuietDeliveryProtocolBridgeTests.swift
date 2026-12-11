import CryptoKit
import Foundation
import NotiSyncProtocol

// After :protocol:assembleNotiSyncProtocolReleaseXCFramework, compile for an arm64 simulator with
// ProtocolModels.swift, ProtocolCodec.swift, SshAgentProtocol.swift, HotspotProtocol.swift and
// HotspotProtocolBridge.swift from NotiSyncKit; run the executable with `xcrun simctl spawn booted`.

// The SSH adapter shares the codec; this is its only dependency on the full crypto stack.
nonisolated enum NSHash {
    static func sha256(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }
}

@main
struct QuietDeliveryProtocolBridgeTests {
    static func main() throws {
        let local = CapturedNotification(sourceClientId: "phone", sourceKey: "k", packageName: "p",
                                         appLabel: "App", postTime: 1)
        precondition(!local.quietDelivery)

        // Same minimal CBOR fixture as ProtocolCodecTest: required labels 0, 1, 2, 3 and 16.
        let legacyWire = Data([0xa5, 0x00, 0x65, 0x70, 0x68, 0x6f, 0x6e, 0x65,
                               0x01, 0x61, 0x6b, 0x02, 0x61, 0x70, 0x03, 0x63,
                               0x41, 0x70, 0x70, 0x10, 0x01])
        let legacy = try ProtocolCodec.decodeCapturedNotification(legacyWire)
        precondition(!legacy.quietDelivery && legacy.sourceClientId == "phone")

        // Six-entry map, adding label 63 with both boolean values through the real KMP bridge.
        for quiet in [false, true] {
            let wire = Data([0xa6]) + legacyWire.dropFirst() + Data([0x18, 0x3f, quiet ? 0xf5 : 0xf4])
            let decoded = try ProtocolCodec.decodeCapturedNotification(wire)
            precondition(decoded.quietDelivery == quiet)
            precondition(!decoded.silentUpdate && decoded.sourceKey == "k" && decoded.postTime == 1)
        }
        print("Quiet-delivery KMP bridge and legacy defaults passed")
    }
}
