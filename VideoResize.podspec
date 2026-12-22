require "json"

package = JSON.parse(File.read(File.join(__dir__, "package.json")))

Pod::Spec.new do |s|
  s.name         = "VideoResize"
  s.version      = package["version"]
  s.summary      = package["description"]
  s.homepage     = "https://example.invalid/react-native-video-resize"
  s.license      = package["license"]
  s.authors      = package["author"]

  s.platforms    = { :ios => "15.1" }
  # Replace homepage and source with the public repository URL before publishing.
  s.source       = { :git => "https://example.invalid/react-native-video-resize.git", :tag => "#{s.version}" }

  s.source_files = "ios/**/*.{h,m,mm,swift,cpp}"
  s.public_header_files = "ios/include/*.h"
  s.frameworks   = "AVFoundation", "CoreMedia", "CoreVideo", "VideoToolbox", "AudioToolbox"

  install_modules_dependencies(s)
end
