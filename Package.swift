// swift-tools-version: 6.0

import Foundation
import PackageDescription

let package = Package(
  name: "VideoResize",
  platforms: [.iOS("15.1")],
  products: [
    .library(name: "VideoResize", targets: ["VideoResize"]),
  ],
  dependencies: [
    .package(name: "ReactNative", path: "../../../../xcframeworks"),
    .package(name: "React-GeneratedCode", path: "../../../ios"),
  ],
  targets: [
    .target(
      name: "VideoResize",
      dependencies: [
        .product(name: "ReactHeaders", package: "ReactNative"),
        .product(name: "ReactNativeHeaders", package: "ReactNative"),
        .product(name: "ReactNativeDependenciesHeaders", package: "ReactNative"),
        .product(name: "ReactAppHeaders", package: "React-GeneratedCode"),
      ],
      path: ".",
      exclude: ["example", "node_modules"].filter {
        FileManager.default.fileExists(atPath: "\(Context.packageDirectory)/\($0)")
      },
      sources: ["ios"],
      publicHeadersPath: "ios/include",
      cxxSettings: [
        .define("DEBUG", .when(configuration: .debug)),
        .define("NDEBUG", .when(configuration: .release)),
      ],
      linkerSettings: [
        .linkedFramework("AVFoundation"),
        .linkedFramework("AudioToolbox"),
        .linkedFramework("CoreMedia"),
        .linkedFramework("CoreVideo"),
        .linkedFramework("VideoToolbox"),
      ]
    ),
  ],
  cxxLanguageStandard: .cxx20
)
