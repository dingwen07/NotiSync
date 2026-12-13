import CryptoKit
import Foundation

// Standalone macOS test. Compile with SshManagedKeyProvider and SshWire, excluding the real Keychain store.
enum SshManagedKeyKeychainStore {
    enum LoadResult { case found(Data), missing, unavailable }
    enum KeyIdEnumeration { case available([String]) }
    private nonisolated(unsafe) static var records = [String: Data]()

    static func save(_ data: Data, keyId: String) -> Bool {
        records[keyId] = data
        return true
    }
    static func load(keyId: String) -> LoadResult { records[keyId].map(LoadResult.found) ?? .missing }
    static func delete(keyId: String) -> Bool { records.removeValue(forKey: keyId) != nil }
    static func keyIds() -> KeyIdEnumeration { .available(Array(records.keys)) }
}

@main
struct SshHybridKeyTests {
    static func main() throws {
        let key = try SshManagedKeyProvider.generate(algorithm: .mlDsa44Ed25519)
        let id = try SshManagedKeyProvider.randomKeyId()
        try SshManagedKeyProvider.store(key, keyId: id)
        let restored = try SshManagedKeyProvider.load(keyId: id)
        precondition(restored == key)

        var reader = SshWireReader(key.publicKeyBlob)
        let wireName = try reader.readUTF8()
        let publicBytes = try reader.readString()
        try reader.requireEnd()
        precondition(wireName == "ssh-mldsa44-ed25519" && publicBytes.count == 1344)
        let message = Data("disposable OpenSSH interop check".utf8)
        var signed = SshWireWriter()
        try signed.writeRaw(Data("SSHSIG".utf8))
        try signed.writeUTF8("test")
        try signed.writeString(Data())
        try signed.writeUTF8("sha512")
        try signed.writeString(Data(SHA512.hash(data: message)))
        let signature = try SshManagedKeyProvider.sign(keyId: id, algorithm: .mlDsa44Ed25519, data: signed.data)
        var sigReader = SshWireReader(signature)
        let method = try sigReader.readUTF8()
        let components = try sigReader.readString()
        try sigReader.requireEnd()
        precondition(method == wireName && components.count == 2484)

        try verify(key: key, signature: signature, message: message)
        let existing: [(SshManagedKeyAlgorithm, SshManagedSignatureAlgorithm)] = [
            (.ed25519, .ed25519), (.ecdsaNistP256, .ecdsaNistP256), (.rsa, .rsaSHA512),
        ]
        for (algorithm, method) in existing {
            let classic = try SshManagedKeyProvider.generate(algorithm: algorithm)
            let sig = try SshManagedKeyProvider.sign(material: classic, algorithm: method, data: signed.data)
            try verify(key: classic, signature: sig, message: message)
            precondition((try? SshManagedKeyProvider.sign(material: classic, algorithm: .mlDsa44Ed25519, data: message)) == nil)
        }
        precondition((try? SshManagedKeyProvider.sign(material: key, algorithm: .ed25519, data: message)) == nil)
        precondition((try? SshManagedKeyProvider.importEncodedPrivateKey(key.privateKeyPKCS8, passphraseUTF8: nil)) == nil)
        let other = try SshManagedKeyProvider.generate(algorithm: .mlDsa44Ed25519)
        for malformed in [key.privateKeyPKCS8.dropLast(), key.privateKeyPKCS8 + Data([0]), other.privateKeyPKCS8] {
            let invalid = SshManagedKeyMaterial(
                algorithm: key.algorithm, publicKeyBlob: key.publicKeyBlob, privateKeyPKCS8: malformed, importedComment: nil
            )
            precondition((try? SshManagedKeyProvider.sign(material: invalid, algorithm: .mlDsa44Ed25519, data: message)) == nil)
        }
        precondition(SshManagedKeyProvider.delete(keyId: id))
        precondition(!SshManagedKeyProvider.contains(keyId: id))
    }

    // Only the public key and SSHSIG envelope are written to disk.
    private static func verify(key: SshManagedKeyMaterial, signature: Data, message: Data) throws {
        let wireName = key.algorithm.publicWireName
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
        defer { try? FileManager.default.removeItem(at: dir) }
        let allowed = dir.appendingPathComponent("allowed")
        let sig = dir.appendingPathComponent("message.sig")
        try "fixture \(wireName) \(key.publicKeyBlob.base64EncodedString())\n".write(to: allowed, atomically: true, encoding: .utf8)
        var envelope = SshWireWriter()
        try envelope.writeRaw(Data("SSHSIG".utf8))
        try envelope.writeUInt32(1)
        try envelope.writeString(key.publicKeyBlob)
        try envelope.writeUTF8("test")
        try envelope.writeString(Data())
        try envelope.writeUTF8("sha512")
        try envelope.writeString(signature)
        let armor = envelope.data.base64EncodedString(options: [.lineLength64Characters, .endLineWithLineFeed])
        try "-----BEGIN SSH SIGNATURE-----\n\(armor)\n-----END SSH SIGNATURE-----\n".write(
            to: sig, atomically: true, encoding: .utf8
        )
        let verifier = Process()
        verifier.executableURL = URL(fileURLWithPath: CommandLine.arguments[1])
        verifier.arguments = ["-Y", "verify", "-f", allowed.path, "-I", "fixture", "-n", "test", "-s", sig.path]
        verifier.environment = ["HOME": dir.path]
        let input = Pipe()
        verifier.standardInput = input
        try verifier.run()
        input.fileHandleForWriting.write(message)
        try input.fileHandleForWriting.close()
        verifier.waitUntilExit()
        precondition(verifier.terminationStatus == 0)
    }
}
