// swift-tools-version: 5.7
// SwiftMath 1.8.0 (github.com/mgriebling/SwiftMath, cd11ac4, MIT) kept here with Latin Modern Math only and one
// added file, PenbrimTypeset.swift: the typesetter and a display's colour are internal in the released package.

import PackageDescription

let package = Package(
    name: "SwiftMath",
    defaultLocalization: "en",
    platforms: [.macOS("12.0")],
    products: [.library(name: "SwiftMath", targets: ["SwiftMath"])],
    targets: [.target(name: "SwiftMath", resources: [.copy("mathFonts.bundle")])]
)
