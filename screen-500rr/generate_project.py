#!/usr/bin/env python3
"""Generate the ScreenCast500RR iOS host, embedded ReplayKit extension and shared scheme."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
from xml.etree import ElementTree as ET
import zlib


APP = "ScreenCast500RR"
BROADCAST = "Broadcast"
ROOT = Path(__file__).resolve().parent
GENERATED = ROOT / ".generated"

# Each of these Swift files is compiled as-is. NinebotProtocol owns H264AnnexB
# and has no third-party dependencies. TailingError is extracted below so that
# the companion does not need the PXC and Zeeho protocol families.
CARWITHIN_SOURCES = [
    "App/EryaProtocol.swift",
    "App/EryaConnection.swift",
    "App/TailingSocket.swift",
    "App/NinebotH264Encoder.swift",
    "App/NinebotProtocol.swift",
    "Sources/TDSCarKitCore/AnnexB.swift",
    "Sources/TDSCarKitCore/Binary.swift",
    "Sources/TDSCarKitCore/Localization.swift",
]


def uid(key):
    return hashlib.sha256(key.encode("utf-8")).hexdigest()[:24].upper()


def pbx(value, depth=0):
    """OpenStep plist writer for PBX scalar, array and dictionary values."""
    indent = "\t" * depth
    if isinstance(value, dict):
        entries = [
            f"{indent}\t{pbx(k)} = {pbx(v, depth+1)};"
            for k, v in value.items()
        ]
        return "{\n" + "\n".join(entries) + "\n" + indent + "}"
    if isinstance(value, list):
        return "(" + ", ".join(pbx(item, depth + 1) for item in value) + ")"
    if isinstance(value, int):
        return str(value)
    return json.dumps(value, ensure_ascii=False)


def write(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content.encode("utf-8") if isinstance(content, str) else content)


def icon_assets():
    # A dash outline and a navigation arrow. RGB, opaque and full-bleed for iOS.
    catalog = GENERATED / "Assets.xcassets"
    icons = catalog / "AppIcon.appiconset"
    meta = {"author": "xcode", "version": 1}
    write(catalog / "Contents.json", json.dumps({"info": meta}) + "\n")
    write(icons / "Contents.json", json.dumps({"images": [
        {"filename": "AppIcon.png", "idiom": "universal", "platform": "ios", "size": "1024x1024"}
    ], "info": meta}) + "\n")

    def mix(a, b, weight):
        w = min(1, max(0, weight))
        return bytes(round(x+(y-x)*w) for x, y in zip(a, b))

    def edge(a, b, x, y):
        dx, dy = b[0]-a[0], b[1]-a[1]
        return (dx*(y-a[1])-dy*(x-a[0]))/math.hypot(dx, dy)

    size = 1024
    pixels = bytearray()
    arrow = [(411, 639), (630, 365), (548, 649), (508, 572)]
    for y in range(size):
        pixels.append(0)  # PNG scanline filter
        for x in range(size):
            dx = max(abs(x-512)-284, 0)
            dy = max(abs(y-511)-169, 0)
            ring = 12.5 - abs(math.hypot(dx, dy)-63)
            color = mix((16, 32, 44), (106, 215, 202), ring + 0.5)
            if 410 <= x <= 631 and 364 <= y <= 650:
                # Concave navigation pointer, expressed as two triangles.
                wedge = max(min(edge(arrow[i], arrow[j], x, y) for i,j in triangle)
                            for triangle in (((0,1),(1,3),(3,0)), ((1,2),(2,3),(3,1))))
                color = mix(color, (255, 213, 115), wedge + 0.5)
            pixels.extend(color)
    def chunk(tag, data):
        return (struct.pack(">I", len(data)) + tag + data +
                struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff))
    header = struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0)
    write(icons / "AppIcon.png", b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) +
          chunk(b"IDAT", zlib.compress(pixels, 9)) + chunk(b"IEND", b""))
    return catalog


def upstream_files(repo):
    files = [repo / item for item in CARWITHIN_SOURCES]
    protocol = repo / "App/TailingProtocol.swift"
    licenses = [repo / "LICENSE", repo / "LICENSES/GPL-3.0.txt"]
    for path in [*files, protocol, *licenses]:
        if not path.is_file():
            raise SystemExit(f"Missing CarWithin input: {path}")
    if "func h264Start(" not in files[0].read_text("utf-8") or "func startH264(" not in files[1].read_text("utf-8"):
        raise SystemExit("--carwithin needs the patched 500RR tree with Erya H.264 support")
    text = protocol.read_text("utf-8")
    start = text.index("enum TailingError: LocalizedError {")
    end = text.index("\n}", start) + 2  # End of the top-level declaration.
    error_file = GENERATED / "TailingError.swift"
    write(error_file, "// From CarWithin/App/TailingProtocol.swift, adapted from xmz28/ninebot_pro.\n"
          "import Foundation\n\n" + text[start:end] + "\n")
    notices = GENERATED / "ATTRIBUTION.txt"
    write(notices, "ScreenCast500RR\n\nIndependent iOS ReplayKit host and broadcast extension.\n"
          "Uses the 500RR-modified CarWithin Erya transport and H.264 encoder.\n"
          "CarWithin — xmz28 and contributors: https://github.com/xmz28/CarWithin\n"
          "Original Ninebot Pro socket, framing and VideoToolbox encoder — xmz28 and contributors:\n"
          "https://github.com/xmz28/ninebot_pro\n"
          "See the bundled upstream LICENSE (GNU AGPL v3) and GPL-3.0.txt.\n")
    # Stage exact bytes into the generated tree so a regenerated project is
    # relocatable, including when its input was on a different Windows volume.
    def stage(path):
        dest = GENERATED / "CarWithin" / path.relative_to(repo)
        write(dest, path.read_bytes())
        return dest
    return [*[stage(path) for path in files], error_file], [*[stage(path) for path in licenses], notices]


def generate(repo):
    external, notices = upstream_files(repo)
    catalog = icon_assets()
    objects = {}

    def obj(key, isa, **attrs):
        ident = uid(key)
        objects[ident] = {"isa": isa, **attrs}
        return ident

    project = ROOT / f"{APP}.xcodeproj"
    refs = []
    def file(path, kind):
        relative = path.relative_to(ROOT).as_posix()
        ref = obj(f"file:{relative}", "PBXFileReference", lastKnownFileType=kind,
                  path=relative, sourceTree="SOURCE_ROOT")
        if ref not in refs:
            refs.append(ref)
        return ref

    def buildfiles(scope, files):
        return [obj(scope + ":" + ref, "PBXBuildFile", fileRef=ref) for ref in files]

    def phase(key, kind, files, **attrs):
        return obj(key, kind, buildActionMask=2147483647, files=files,
                   runOnlyForDeploymentPostprocessing=0, **attrs)

    def configurations(scope, common):
        configs = []
        for name in ("Debug", "Release"):
            settings = dict(common)
            if scope == "project":
                settings.update(SWIFT_OPTIMIZATION_LEVEL="-Onone" if name == "Debug" else "-O",
                                DEBUG_INFORMATION_FORMAT="dwarf" if name == "Debug" else "dwarf-with-dsym")
            configs.append(obj(scope+name, "XCBuildConfiguration", name=name, buildSettings=settings))
        return obj(scope+":configs", "XCConfigurationList", buildConfigurations=configs,
                   defaultConfigurationIsVisible=0, defaultConfigurationName="Release")

    products = {}
    for target, suffix, kind in [(APP, "app", "wrapper.application"), (BROADCAST, "appex", "wrapper.app-extension")]:
        products[target] = obj("product:"+target, "PBXFileReference", explicitFileType=kind,
                               path=f"{target}.{suffix}", sourceTree="BUILT_PRODUCTS_DIR",
                               includeInIndex=0)
    shared = sorted((ROOT / "Shared").rglob("*.swift"))
    for target, folder in [(APP, "Host"), (BROADCAST, "Broadcast")]:
        extension = target == BROADCAST
        local = sorted((ROOT / folder).rglob("*.swift"))
        if not local:
            raise SystemExit(f"{folder}/ needs a Swift entry point before generation")
        info = ROOT / folder / "Info.plist"
        if not info.is_file():
            raise SystemExit(f"Missing {info}")
        file(info, "text.plist.xml")
        sources = [file(p, "sourcecode.swift") for p in local+shared+(external if extension else [])]
        resources = [] if extension else [file(catalog, "folder.assetcatalog"), *[file(p, "text") for p in notices]]
        phases = [phase(target+":src", "PBXSourcesBuildPhase", buildfiles(target+":src", sources)),
                  phase(target+":fw", "PBXFrameworksBuildPhase", []),
                  phase(target+":resources", "PBXResourcesBuildPhase", buildfiles(target+":res", resources))]
        dependencies = []
        settings = dict(PRODUCT_NAME=target, PRODUCT_MODULE_NAME=target,
                        PRODUCT_BUNDLE_IDENTIFIER="local.zx500rr.screencast" + (".Broadcast" if extension else ""),
                        INFOPLIST_FILE=f"{folder}/Info.plist", GENERATE_INFOPLIST_FILE="NO",
                        CURRENT_PROJECT_VERSION="1", MARKETING_VERSION="0.1.0",
                        CODE_SIGN_STYLE="Automatic", ENABLE_DEBUG_DYLIB="NO",
                        LD_RUNPATH_SEARCH_PATHS=["$(inherited)", "@executable_path/Frameworks"])
        if extension:
            settings.update(APPLICATION_EXTENSION_API_ONLY="YES", SKIP_INSTALL="YES")
            settings["LD_RUNPATH_SEARCH_PATHS"].append("@executable_path/../../Frameworks")
        else:
            settings["ASSETCATALOG_COMPILER_APPICON_NAME"] = "AppIcon"
            embedded = obj("embed:product", "PBXBuildFile", fileRef=products[BROADCAST],
                           settings={"ATTRIBUTES": ["RemoveHeadersOnCopy"]})
            phases.append(phase("embed:phase", "PBXCopyFilesBuildPhase", [embedded],
                                name="Embed App Extensions", dstPath="", dstSubfolderSpec=13))
            proxy = obj("proxy", "PBXContainerItemProxy", containerPortal=uid("project"),
                        proxyType=1, remoteGlobalIDString=uid("target:"+BROADCAST), remoteInfo=BROADCAST)
            dependencies.append(obj("dependency", "PBXTargetDependency", target=uid("target:"+BROADCAST),
                                    targetProxy=proxy))
        obj("target:"+target, "PBXNativeTarget", name=target, productName=target,
            productType="com.apple.product-type." + ("app-extension" if extension else "application"),
            productReference=products[target], buildPhases=phases, buildRules=[], dependencies=dependencies,
            buildConfigurationList=configurations(target, settings))

    products_group = obj("products", "PBXGroup", children=list(products.values()), name="Products", sourceTree="<group>")
    root_group = obj("root", "PBXGroup", children=refs + [products_group], sourceTree="<group>")
    common = dict(SDKROOT="iphoneos", SUPPORTED_PLATFORMS="iphoneos iphonesimulator",
                  IPHONEOS_DEPLOYMENT_TARGET="16.0", TARGETED_DEVICE_FAMILY="1,2", SWIFT_VERSION="5.0",
                  CLANG_ENABLE_MODULES="YES", SUPPORTS_MACCATALYST="NO", ENABLE_USER_SCRIPT_SANDBOXING="YES")
    obj("project", "PBXProject", attributes={"LastUpgradeCheck":"1600"},
        buildConfigurationList=configurations("project", common), compatibilityVersion="Xcode 14.0",
        developmentRegion="zh-Hans", knownRegions=["zh-Hans", "en", "Base"],
        mainGroup=root_group, productRefGroup=products_group, projectDirPath="", projectRoot="",
        targets=[uid("target:"+APP), uid("target:"+BROADCAST)])
    document = dict(archiveVersion=1, classes={}, objectVersion=56, objects=objects, rootObject=uid("project"))
    write(project / "project.pbxproj", "// !$*UTF8*$!\n" + pbx(document) + "\n")
    make_scheme(project)
    return project


def make_scheme(project):
    app_ref = dict(BuildableIdentifier="primary", BlueprintIdentifier=uid("target:"+APP),
                   BuildableName=f"{APP}.app", BlueprintName=APP, ReferencedContainer=f"container:{project.name}")
    scheme = ET.Element("Scheme", LastUpgradeVersion="1600", version="1.3")
    build = ET.SubElement(scheme, "BuildAction", parallelizeBuildables="YES", buildImplicitDependencies="YES")
    entry = ET.SubElement(ET.SubElement(build, "BuildActionEntries"), "BuildActionEntry",
                          buildForTesting="YES", buildForRunning="YES", buildForProfiling="YES",
                          buildForArchiving="YES", buildForAnalyzing="YES")
    ET.SubElement(entry, "BuildableReference", **app_ref)
    launch = ET.SubElement(scheme, "LaunchAction", buildConfiguration="Debug",
                           selectedDebuggerIdentifier="Xcode.DebuggerFoundation.Debugger.LLDB",
                           selectedLauncherIdentifier="Xcode.DebuggerFoundation.Launcher.LLDB",
                           launchStyle="0", useCustomWorkingDirectory="NO", ignoresPersistentStateOnLaunch="NO")
    ET.SubElement(ET.SubElement(launch, "BuildableProductRunnable", runnableDebuggingMode="0"), "BuildableReference", **app_ref)
    ET.SubElement(scheme, "AnalyzeAction", buildConfiguration="Debug")
    ET.SubElement(scheme, "ArchiveAction", buildConfiguration="Release", revealArchiveInOrganizer="YES")
    ET.indent(scheme, space="  ")
    write(project / "xcshareddata/xcschemes" / f"{APP}.xcscheme", ET.tostring(scheme, encoding="utf-8", xml_declaration=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--carwithin", required=True, type=Path, help="500RR-patched CarWithin repository")
    print(generate(parser.parse_args().carwithin.resolve()))

