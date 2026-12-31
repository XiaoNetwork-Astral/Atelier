"""Check the packaged Fabric/stdio archive against production sources only."""

import hashlib
import json
from pathlib import Path
import re
import sys
from zipfile import ZipFile


MINECRAFT = "1.21.1"
JAVA = 21
NAMESPACE = "intermediary"
ICON = "assets/atelier/icon.png"
ICON_SHA256 = "1546062312db23dc61cac7c5adab892b30aa08ec4dc3d773f76d0ed903d44a60"


def require(ok, description):
    if not ok:
        raise SystemExit(description)


def production_files():
    classes = {}
    resources = {}
    for side in ("main", "client"):
        root = Path("src") / side
        java = root / "java"
        for file in java.rglob("*.java"):
            classes[file.relative_to(java).with_suffix(".class").as_posix()] = side
        assets = root / "resources"
        for file in assets.rglob("*"):
            if file.is_file():
                resources[file.relative_to(assets).as_posix()] = side
    return classes, resources


def verify(path, number):
    classes, resources = production_files()
    manifest = "META-INF/MANIFEST.MF"
    with ZipFile(path) as jar:
        files = set()
        client = set()
        metadata = {}
        for entry in jar.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            require(name not in files, "Duplicate JAR entries")
            files.add(name)
            data = jar.read(entry)
            if name.endswith(".class"):
                owner = re.sub(r"\$[^/]+\.class$", ".class", name)
                require(owner in classes, f"Unexpected class: {name}")
                require(data[:4] == b"\xca\xfe\xba\xbe" and int.from_bytes(data[6:8], "big") == JAVA + 44,
                        f"Not Java {JAVA}: {name}")
                side = classes[owner]
            else:
                require(name == manifest or name in resources, f"Unexpected resource: {name}")
                if name == ICON:
                    require(hashlib.sha256(data).hexdigest() == ICON_SHA256, "Unexpected Atelier icon content")
                else:
                    require(name.endswith((".json", ".vsh", ".fsh", ".version")) or name == manifest,
                            f"Unreviewed resource type: {name}")
                if name in ("fabric.mod.json", "atelier.version", manifest):
                    metadata[name] = data
                side = resources.get(name)
            if side == "client":
                client.add(name)

        require(classes.keys() <= files and resources.keys() <= files, "Missing production classes or resources")
        mod = json.loads(metadata["fabric.mod.json"])
        require(mod.get("icon") == ICON and ICON in files, "Missing or misdeclared Atelier icon")
        version = mod["version"]
        suffix = f"ci.{number}" if number else "dev"
        require(mod["id"] == "atelier" and "jars" not in mod, "Unexpected mod identity or bundled JAR")
        require(re.fullmatch(r"\d+\.\d+\.\d+-" + re.escape(suffix), version), "Unexpected build version")
        require(metadata["atelier.version"].decode().strip() == version, "MCP version mismatch")
        require(path.name == f"atelier-mc{MINECRAFT}-{version}.jar", "Inconsistent archive name")
        deps = mod["depends"]
        require(deps["minecraft"] == MINECRAFT and deps["axiom"] == ["6.2.0", "6.2.1"]
                and deps["java"] == f">={JAVA}" and "fabric-api" in deps and "fabricloader" in deps,
                "Unverified Minecraft, Axiom, Java or Fabric dependency")
        for side in ("main", "client"):
            for entry in mod["entrypoints"][side]:
                require(classes[entry.replace(".", "/") + ".class"] == side, "Wrong entrypoint side")

        lines = metadata[manifest].decode().replace("\r\n", "\n").replace("\n ", "").splitlines()
        attrs = dict(line.split(": ", 1) for line in lines if ": " in line)
        require(attrs["Main-Class"] == "me.bluefunny.atelier.bridge.StdioBridge"
                and attrs["Fabric-Mapping-Namespace"] == NAMESPACE
                and attrs["Fabric-Jar-Type"] == "classes"
                and attrs["Fabric-Loom-Split-Environment"] == "true", "Unexpected manifest")
        require(set(attrs["Fabric-Loom-Client-Only-Entries"].split(";")) == client,
                "Client-only entries do not match the source sets")

    print(f"{path.name} ({len(files)} files) SHA-256 {hashlib.sha256(path.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    verify(Path(sys.argv[1]), sys.argv[2])
