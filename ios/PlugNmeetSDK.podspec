Pod::Spec.new do |s|
  s.name             = 'PlugNmeetSDK'
  s.version          = '1.0.0'
  s.summary          = 'Hybrid WebView + Native LiveKit meeting SDK for native iOS OA apps.'
  s.homepage         = 'https://github.com/mynaparrot/plugNmeet-client'
  s.license          = { :type => 'MIT' }
  s.author           = { 'PlugNmeet OA Integration' => 'dev@example.com' }
  s.source           = { :path => '.' }

  s.ios.deployment_target = '14.0'
  s.swift_version = '5.9'

  s.source_files = 'Sources/PlugNmeetCore/**/*.swift', 'Sources/PlugNmeetSDK/**/*.swift'
  s.frameworks   = 'UIKit', 'WebKit', 'AVFoundation', 'ReplayKit'

  s.dependency 'LiveKitClient', '>= 2.21.0', '< 3.0'
end
