"""Run the packaged Fabric mod on a dedicated loopback server with two disposable clients."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import uuid


MINECRAFT = "1.21.1"
ROLES = ("PortBuilder", "PortObserver")
CLIENT_OPTIONS = """lang:zh_cn
guiScale:2
renderDistance:3
simulationDistance:5
maxFps:24
pauseOnLostFocus:false
onboardAccessibility:false
skipMultiplayerWarning:true
soundCategory_master:0.0
tutorialStep:none
graphicsMode:0
mipmapLevels:0
"""


def offline_uuid(name):
    digest = hashlib.md5(("OfflinePlayer:" + name).encode(), usedforsecurity=False).digest()
    return str(uuid.UUID(bytes=digest, version=3))


def configure(folder, port, world):
    properties = f"""server-ip=127.0.0.1
server-port={port}
online-mode=false
enforce-secure-profile=false
allow-flight=true
spawn-protection=0
gamemode=creative
force-gamemode=true
difficulty=peaceful
generate-structures=false
level-type=flat
generator-settings={{"layers":[{{"block":"minecraft:bedrock","height":1}},{{"block":"minecraft:dirt","height":2}},{{"block":"minecraft:grass_block","height":1}}],"biome":"minecraft:plains"}}
level-seed=12345
level-name=atelier-port-{world}
max-players=2
simulation-distance=3
view-distance=3
max-tick-time=120000
pause-when-empty-seconds=0
enable-query=false
enable-rcon=false
"""
    operator = dict(uuid=offline_uuid(ROLES[0]), name=ROLES[0], level=4, bypassesPlayerLimit=False)
    (folder / "server.properties").write_text(properties, encoding="utf-8")
    (folder / "ops.json").write_text(json.dumps([operator]), encoding="utf-8")
    # The obsolete global limit must not stop both players holding a plot at the same time.
    (folder / "config").mkdir(exist_ok=True)
    (folder / "config/atelier-scratch.properties").write_text("perPlayer=1\nmaxAreas=1\n", encoding="utf-8")
    for role in ROLES:
        (folder / role).mkdir()
        (folder / role / "options.txt").write_text(CLIENT_OPTIONS, encoding="utf-8")


def launch(config, folder, port, world, role):
    server = role == "server"
    runtime = config["server" if server else "client"]
    work = folder if server else folder / role
    args = [
        "-Xmx640m" if server else "-Xmx748m", "-Xms128m", "-XX:+UseSerialGC",
        "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-Djava.awt.headless=true",
        "-Datelier.portSmoke=true", "-Datelier.portWorld=" + str(world),
        "-Dfabric.addMods=" + os.pathsep.join(config["mods"]), "-Duser.home=" + str(work / "home"),
    ]
    if not server:
        args.extend(["-Datelier.peer=" + role, "-Datelier.serverPort=" + str(port)])
        if sys.platform == "darwin":
            args.append("-XstartOnFirstThread")
    args.extend(["-cp", os.pathsep.join(runtime["classpath"]), runtime["main"]])
    if server:
        args.append("nogui")
    else:
        args.extend(["--assetIndex", config["assetIndex"], "--assetsDir", config["assetsDir"],
                     "--gameDir", str(work), "--username", role, "--width", "640", "--height", "360"])
    # A production client classpath can exceed the Windows command line limit.
    text = "".join('"' + arg.replace("\\", "\\\\").replace('"', '\\"') + '"\n' for arg in args)
    (work / "peer.args").write_text(text, encoding="utf-8")
    with (work / "peer.log").open("wb") as log:
        return subprocess.Popen([runtime["java"], "@peer.args"], cwd=work,
                                stdin=subprocess.PIPE if server else subprocess.DEVNULL,
                                stdout=log, stderr=subprocess.STDOUT,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))


def stop(processes):
    server = processes.get("server")
    try:
        if server and server.poll() is None:
            try:
                server.stdin.write(b"stop\n")
                server.stdin.flush()
                server.wait(timeout=45)
            except (OSError, subprocess.TimeoutExpired):
                pass
    finally:
        for process in processes.values():
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)


def run(config, folder):
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    world = uuid.uuid4()
    configure(folder, port, world)
    processes = {}

    def log(role):
        work = folder if role == "server" else folder / role
        return (work / "peer.log").read_text(encoding="utf-8", errors="replace")

    def wait_for(predicate, phase):
        deadline = time.monotonic() + 150
        while not predicate():
            if time.monotonic() >= deadline:
                raise TimeoutError("Timed out waiting for " + phase)
            for role, process in processes.items():
                if process.poll() is not None and (role == "server" or process.returncode
                                                   or not (folder / role / "undone").is_file()):
                    raise RuntimeError(f"{role} exited at {phase} with status {process.returncode}")
            time.sleep(0.35)

    license_file = folder / "eula.txt"
    with license_file.open("x", encoding="utf-8") as f:
        f.write("eula=true\n")
    try:
        processes["server"] = launch(config, folder, port, world, "server")
        wait_for(lambda: "Done (" in log("server"), "server startup")
        if f"127.0.0.1:{port}" not in log("server"):
            raise RuntimeError("Server did not report the designated loopback address")
        # Starting both 1.21.1 clients together can abort native font atlas initialization.
        builder, observer = ROLES
        processes[builder] = launch(config, folder, port, world, builder)
        login_message = f"{builder} joined the game"
        wait_for(lambda: login_message in log("server"), "builder login")
        processes[observer] = launch(config, folder, port, world, observer)
        ready_files = [folder / role / "ready" for role in ROLES]
        wait_for(lambda: all(file.is_file() for file in ready_files), "both logins and cameras")
        wait_for(lambda: all(processes[r].poll() is not None for r in ROLES), "clients to finish")
    finally:
        try:
            stop(processes)
        finally:
            license_file.unlink(missing_ok=True)

    if "Scratch queue permission recovery passed" not in log("server"):
        raise RuntimeError("Dedicated server did not exercise scratch queue recovery")

    for role, process in processes.items():
        passed = ("Dedicated server round trip and permissions passed" if role == "server"
                  else role + " observed placement and undo")
        output = log(role)
        if process.returncode != 0 or passed not in output or "Atelier initialized with Axiom " + config["axiom"] not in output:
            raise RuntimeError(f"{role} verification failed, see peer.log")
        print(passed)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--axiom", choices=("6.2.0", "6.2.1"), default="6.2.0")
    parser.add_argument("--accept-eula", action="store_true", required=True,
                        help="confirm you accept the Minecraft EULA for this isolated test")
    options = parser.parse_args()
    smoke = Path(__file__).resolve().parents[1] / "build/smoke"
    data = smoke / ("peers-" + options.axiom + ".json")
    if not data.is_file():
        parser.error("Run preparePeers for the selected Minecraft and Axiom versions first")
    config = json.loads(data.read_text(encoding="utf-8"))
    if (config["minecraft"], config["axiom"]) != (MINECRAFT, options.axiom):
        parser.error("Launch metadata mismatch, rerun preparePeers")
    folder = Path(tempfile.mkdtemp(prefix="peers-", dir=smoke))
    print("Isolated test directory", folder, flush=True)
    for name in ("libraries", "versions", ".fabric"):
        cached = smoke / ("server-" + options.axiom) / name
        if cached.is_dir():
            shutil.copytree(cached, folder / name)
    run(config, folder)
    print("Atelier peer test passed", MINECRAFT, options.axiom)


if __name__ == "__main__":
    main()
