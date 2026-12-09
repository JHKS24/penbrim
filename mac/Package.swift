// swift-tools-version:6.0
import PackageDescription

let package = Package(
    name: "PenLensMac",
    defaultLocalization: "ko",
    platforms: [.macOS(.v14)],
    products: [.library(name: "PenLensSync", targets: ["PenLensSync"])],
    targets: [
        .target(name: "PenLensSync", resources: [.copy("Resources/answer")]),
        .executableTarget(name: "PenLens", dependencies: ["PenLensSync"], resources: [.process("Resources")], swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
