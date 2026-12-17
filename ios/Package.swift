// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "PlugNmeetSDK",
    platforms: [
        .iOS(.v14),
        .macOS(.v12)
    ],
    products: [
        .library(
            name: "PlugNmeetCore",
            targets: ["PlugNmeetCore"]
        ),
        .library(
            name: "PlugNmeetSDK",
            targets: ["PlugNmeetSDK"]
        )
    ],
    dependencies: [
        .package(url: "https://github.com/livekit/client-sdk-swift.git", from: "2.21.0")
    ],
    targets: [
        .target(
            name: "PlugNmeetCore",
            dependencies: []
        ),
        .target(
            name: "PlugNmeetSDK",
            dependencies: [
                "PlugNmeetCore",
                .product(name: "LiveKit", package: "client-sdk-swift")
            ]
        ),
        .testTarget(
            name: "PlugNmeetCoreTests",
            dependencies: ["PlugNmeetCore"]
        )
    ]
)
