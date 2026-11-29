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
    dependencies: [
        // Mac app updates (EdDSA-signed appcast on GitHub Releases).
        .package(url: "https://github.com/sparkle-project/Sparkle", exact: "2.10.1"),
    ],
    targets: [
        // Pure protocol: framing, messages, identity, pairing URI, file names.
        .target(name: "SynqProtocol"),
        // The host role over Network.framework: TLS, pinning, pairing, control connections.
        .target(name: "SynqHost", dependencies: ["SynqProtocol"]),
        // A stdin/stdout-driven host for the Kotlin interop tests.
        .executableTarget(name: "synq-testhost", dependencies: ["SynqHost", "SynqProtocol"]),
        // The menu bar app. scripts/build-mac.sh wraps it into synq.app and signs it.
        .executableTarget(
            name: "SynqMac",
            dependencies: ["SynqHost", "SynqProtocol", .product(name: "Sparkle", package: "Sparkle")],
            linkerSettings: [.unsafeFlags(["-Xlinker", "-rpath", "-Xlinker", "@executable_path/../Frameworks"])]
        ),
        .testTarget(
            name: "SynqProtocolTests",
            dependencies: ["SynqProtocol", "SynqHost"]
        ),
    ]
)
