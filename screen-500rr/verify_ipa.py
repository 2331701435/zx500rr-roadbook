"""Check the actual iOS device binaries, bundled ReplayKit service and install metadata."""
import hashlib
import plistlib
import struct
import sys
import zipfile
from pathlib import Path


def require(condition, message):
    if not condition:
        raise ValueError(message)


def inspect_executable(data):
    magic, cpu, _, kind, commands, size, _, _ = struct.unpack_from("<8I", data)
    require((magic, cpu, kind) == (0xFEEDFACF, 0x0100000C, 2), "Expected an arm64 Mach-O executable")
    offset = 32
    build = None
    for _ in range(commands):
        command, length = struct.unpack_from("<II", data, offset)
        require(length >= 8 and offset + length <= 32 + size <= len(data), "Invalid Mach-O command")
        if command == 0x32:
            build = struct.unpack_from("<III", data, offset + 8)
        offset += length
    require(offset == 32 + size and build and build[:2] == (2, 16 << 16), "Expected iPhoneOS 16.0 minimum")


def verify(path):
    with zipfile.ZipFile(path) as archive:
        require(archive.testzip() is None, "Damaged ZIP")
        names = archive.namelist()
        host = "Payload/ScreenCast500RR.app/"
        upload = host + "PlugIns/Broadcast.appex/"
        identifiers = ("local.zx500rr.screencast", "local.zx500rr.screencast.Broadcast")
        for root, bundle_id in zip((host, upload), identifiers):
            info = plistlib.loads(archive.read(root + "Info.plist"))
            require(info["CFBundleIdentifier"] == bundle_id, "Unexpected bundle ID")
            require((info["CFBundleShortVersionString"], info["CFBundleVersion"]) == ("0.1.0", "1"), "Unexpected version")
            require(info["CFBundleSupportedPlatforms"] == ["iPhoneOS"] and info["MinimumOSVersion"] == "16.0", "Incorrect platform")
            require(bool(info.get("NSLocalNetworkUsageDescription")), "Local network privacy string missing")
            exe = root + info["CFBundleExecutable"]
            require(archive.getinfo(exe).external_attr >> 16 & 0o111, "Missing executable permission")
            inspect_executable(archive.read(exe))
            if root == upload:
                extension = info["NSExtension"]
                require(extension["NSExtensionPointIdentifier"] == "com.apple.broadcast-services-upload", "Incorrect extension point")
                require(extension["NSExtensionPrincipalClass"] == "Broadcast.SampleHandler", "Incorrect ReplayKit handler")
                require(extension.get("RPBroadcastProcessMode") == "RPBroadcastProcessModeSampleBuffer", "Missing ReplayKit sample buffer mode")
        require(host + "Assets.car" in names, "Missing compiled assets")
        require(not any(n.rsplit("/", 1)[-1] in ("certificate.p7b", "leaf.cer", "private.x963", "embedded.mobileprovision") for n in names), "Unexpected signing or accessory resource")
    print(f"{path.name}: app + ReplayKit extension, arm64 iPhoneOS 16.0+, {path.stat().st_size} bytes")
    print("SHA-256", hashlib.sha256(path.read_bytes()).hexdigest())


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
