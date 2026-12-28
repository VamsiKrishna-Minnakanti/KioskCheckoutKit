// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KioskCheckoutKit",
    platforms: [
        .iOS(.v17),
        .macOS(.v14)
    ],
    products: [
        .library(
            name: "KioskCheckoutCore",
            targets: ["KioskCheckoutCore"]
        ),
        .library(
            name: "KioskCheckoutSwiftUI",
            targets: ["KioskCheckoutSwiftUI"]
        )
    ],
    targets: [
        .target(
            name: "KioskCheckoutCore",
            path: "swift/Sources/KioskCheckoutCore",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ]
        ),
        .target(
            name: "KioskCheckoutSwiftUI",
            dependencies: ["KioskCheckoutCore"],
            path: "swift/Sources/KioskCheckoutSwiftUI",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ]
        ),
        .testTarget(
            name: "KioskCheckoutCoreTests",
            dependencies: ["KioskCheckoutCore"],
            path: "swift/Tests/KioskCheckoutCoreTests",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ]
        )
    ]
)
