#!/bin/sh
set -eu
framework_dir=$(cd "${1:?Pass the macOS directory containing OpenSSL.framework}" && pwd)
cd "$(dirname "$0")/.."
test_dir=$(mktemp -d "${TMPDIR:-/tmp}/notisync-ios-ssh-tests.XXXXXX")
trap 'rm -rf "$test_dir"' EXIT
unset SSH_AUTH_SOCK
xcrun clang -fblocks -Wall -Wextra -F"$framework_dir" \
    -c ios/NotiSync/NotiSyncOpenSSLBridge.c -o "$test_dir/bridge.o"
xcrun swiftc -parse-as-library -module-cache-path "$test_dir/modules" \
    -F"$framework_dir" -framework OpenSSL -Xlinker -rpath -Xlinker "$framework_dir" \
    -import-objc-header ios/NotiSync/NotiSyncOpenSSLBridge.h \
    ios/NotiSync/SshWire.swift ios/NotiSync/SshManagedKeyProvider.swift \
    ios/Tests/SshHybridKeyTests.swift "$test_dir/bridge.o" -o "$test_dir/ssh-tests"
"$test_dir/ssh-tests" "$(command -v ssh-keygen)"
