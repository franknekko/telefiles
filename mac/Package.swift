// swift-tools-version:5.9
import PackageDescription

let tdPrefix = "/opt/homebrew/opt/tdlib"

let package = Package(
    name: "Telefiles",
    platforms: [.macOS(.v14)],
    dependencies: [.package(url: "https://github.com/airbnb/lottie-ios.git", exact: "4.5.1")],
    targets: [
        .target(
            name: "CTDLib",
            linkerSettings: [
                .unsafeFlags(["-L\(tdPrefix)/lib", "-Xlinker", "-rpath", "-Xlinker", "\(tdPrefix)/lib"]),
                .linkedLibrary("tdjson"),
            ]
        ),
        .executableTarget(name: "Telefiles", dependencies: ["CTDLib", .product(name: "Lottie", package: "lottie-ios")]),
    ]
)
