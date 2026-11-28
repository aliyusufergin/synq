// swift-tools-version: 6.2
import PackageDescription

let package = Package(
    name: "SynqKit",
    platforms: [.macOS(.v26)],
    products: [
        .library(name: "SynqProtocol", targets: ["SynqProtocol"]),
        .library(name: "SynqHost", targets: ["SynqHost"]),
        .executable(name: "synq-testhost", targets: ["synq-testhost"]),
        .executable(name: "SynqMac", targets: ["SynqMac"]),
    ],
    targets: [
        // Pure protocol: framing, messages, identity, pairing URI, file names.
        .target(name: "SynqProtocol"),
        // The host role over Network.framework: TLS, pinning, pairing, control connections.
        .target(name: "SynqHost", dependencies: ["SynqProtocol"]),
        // A stdin/stdout-driven host for the Kotlin interop tests.
        .executableTarget(name: "synq-testhost", dependencies: ["SynqHost", "SynqProtocol"]),
        // The menu bar app. scripts/build-mac.sh wraps it into synq.app and signs it.
        .executableTarget(name: "SynqMac", dependencies: ["SynqHost", "SynqProtocol"]),
        .testTarget(
            name: "SynqProtocolTests",
            dependencies: ["SynqProtocol", "SynqHost"]
        ),
    ]
)
