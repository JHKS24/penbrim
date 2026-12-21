// swift-tools-version:6.0
import PackageDescription

let package = Package(
    name: "PenLensMac",
    defaultLocalization: "ko",
    platforms: [.macOS(.v14)],
    products: [.library(name: "PenLensSync", targets: ["PenLensSync"])],
    dependencies: [.package(path: "Vendor/SwiftMath")],
    targets: [
        .target(name: "PenLensSync", dependencies: [.product(name: "SwiftMath", package: "SwiftMath")],
                resources: [.copy("Resources/answer"), .copy("Resources/math"), .copy("Resources/errors")]),
        .executableTarget(name: "PenLens", dependencies: ["PenLensSync"], resources: [.process("Resources")], swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
