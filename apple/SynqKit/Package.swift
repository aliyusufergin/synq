// swift-tools-version: 6.2
import PackageDescription

let package = Package(
    name: "SynqKit",
    platforms: [.macOS(.v26)],
    products: [
        .library(name: "SynqProtocol", targets: ["SynqProtocol"]),
    ],
    targets: [
        .target(name: "SynqProtocol"),
        .testTarget(
            name: "SynqProtocolTests",
            dependencies: ["SynqProtocol"]
        ),
    ]
)
