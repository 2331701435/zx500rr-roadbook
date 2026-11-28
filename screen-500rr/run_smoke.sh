#!/bin/bash
set -euo pipefail
upstream="$(cd "$1" && pwd)"
cd "$(dirname "$0")"
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT
xcrun --sdk macosx swiftc -swift-version 5 Shared/*.swift Tests/BridgeSmoke.swift -o "$temp/bridge-smoke"
"$temp/bridge-smoke"
xcrun --sdk macosx swiftc -swift-version 5 \
  "$upstream/App/EryaProtocol.swift" "$upstream/App/EryaConnection.swift" \
  "$upstream/App/TailingSocket.swift" "$upstream/App/NinebotH264Encoder.swift" "$upstream/App/NinebotProtocol.swift" \
  "$upstream/Sources/TDSCarKitCore/AnnexB.swift" "$upstream/Sources/TDSCarKitCore/Binary.swift" \
  "$upstream/Sources/TDSCarKitCore/Localization.swift" .generated/TailingError.swift \
  Broadcast/BroadcastVideoPipeline.swift Tests/VideoSmoke.swift -o "$temp/video-smoke"
"$temp/video-smoke"
