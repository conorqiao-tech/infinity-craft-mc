#!/usr/bin/env python3
"""Run the Infinity Fabric world and its Geyser bridge together, with automatic Java setup."""
import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import socket
import stat

from runtime import install_java, java_in
import community
import owner_rules
import world_refresh

ROOT = Path(__file__).resolve().parent
EULA_URL = "https://www.minecraft.net/eula"
OUTPUT = None

# These are observed native snapshot-5 messages, not an exhaustive list of
# Minecraft save failures. Anchor the logger prefix so ordinary player chat
# containing the same words does not by itself trigger this safeguard.
WORLD_SAVE_FAILURE = re.compile(
    r"^\[[0-9]{2}:[0-9]{2}:[0-9]{2}\] \[[^\]\r\n]{1,160}/(?:ERROR|FATAL)\]"
    r"(?:: | \(Minecraft\) )(?:Failed to store entity chunk |Failed to store chunk |Failed to save chunk )"
)


def emit(message):
    print(message, flush=True)
    if OUTPUT:
        OUTPUT(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch(entry, root=ROOT):
    destination = (root / entry["path"]).resolve()
    if not destination.is_relative_to(root.resolve()):
        raise RuntimeError("Dependency path escapes the server folder")
    if destination.is_file() and sha256(destination) == entry["sha256"]:
        return
    if not entry["url"].startswith("https://"):
        raise RuntimeError("Downloads must use HTTPS")
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_suffix(destination.suffix + ".download")
    emit("Downloading " + destination.name)
    try:
        request = urllib.request.Request(entry["url"], headers={"User-Agent": "InfinityArmor-Crossplay/2.4.0"})
        with urllib.request.urlopen(request, timeout=90) as response, temporary.open("wb") as output:
            shutil.copyfileobj(response, output)
        if sha256(temporary) != entry["sha256"]:
            raise RuntimeError("Checksum mismatch: " + destination.name)
        temporary.replace(destination)
    finally:
        temporary.unlink(missing_ok=True)


# Mod jar families this launcher pins. An upgrade replaces their versions, so an
# older copy left beside the new one would load twice; other mods are left alone.
MANAGED_MODS = ("Infinity-Armor-", "fabric-api-", "polymer-bundled-", "Floodgate-Fabric-", "floodgate-fabric-",
                "ViaFabric-", "ViaVersion-", "ViaBackwards-")


def setup(root=ROOT):
    lock = json.loads((root / "dependencies.lock.json").read_text())
    for entry in lock["downloads"]:
        fetch(entry, root)
    for entry in lock["bundled"]:
        file = root / entry["path"]
        if not file.is_file() or sha256(file) != entry["sha256"]:
            raise RuntimeError("Bundled file is missing or changed: " + entry["path"])
    pinned = {(root / entry["path"]).resolve() for entry in lock["downloads"] + lock["bundled"]}
    for jar in sorted((root / "fabric/mods").glob("*.jar")):
        if jar.name.startswith(MANAGED_MODS) and jar.resolve() not in pinned:
            emit("Removing superseded " + jar.name)
            jar.unlink()


class PropertiesError(ValueError):
    """A properties file the launcher cannot interpret exactly as Java would."""


PROPERTY_WHITESPACE = " \t\f"
PROPERTY_ESCAPES = {"t": "\t", "n": "\n", "r": "\r", "f": "\f"}
PROPERTY_SAVE_ESCAPES = {"\t": "\\t", "\n": "\\n", "\r": "\\r", "\f": "\\f"}
HEX_DIGITS = "0123456789abcdefABCDEF"


def property_text(text, label, number):
    """Apply java.util.Properties escapes to one key or value."""
    result = []
    index = 0
    while index < len(text):
        char = text[index]
        index += 1
        if char != "\\":
            result.append(char)
            continue
        if index == len(text):
            raise PropertiesError(label + " line " + str(number) + " ends with an incomplete escape. Fix the file before starting.")
        char = text[index]
        index += 1
        if char == "u":
            digits = text[index:index + 4]
            if len(digits) < 4 or any(digit not in HEX_DIGITS for digit in digits):
                raise PropertiesError(label + " line " + str(number) + " has a malformed \\uXXXX escape. "
                                      "Use exactly four hexadecimal digits, then start again.")
            result.append(chr(int(digits, 16)))
            index += 4
        else:
            result.append(PROPERTY_ESCAPES.get(char, char))
    try:
        # Java strings are UTF-16; join escaped surrogate pairs and refuse halves.
        return "".join(result).encode("utf-16-le", "surrogatepass").decode("utf-16-le")
    except UnicodeDecodeError:
        raise PropertiesError(label + " line " + str(number) + " has an unpaired \\uD800-\\uDFFF escape. "
                              "Fix the file before starting.") from None


def parse_properties(text, label="server.properties"):
    """Parse decoded text with java.util.Properties.load rules; later duplicates win, as in Java."""
    result = {}
    lines = re.split("\r\n|\r|\n", text)
    index = 0
    while index < len(lines):
        number = index + 1
        line = lines[index].lstrip(PROPERTY_WHITESPACE)
        index += 1
        if not line or line[0] in "#!":
            continue
        logical = ""
        # An odd run of trailing backslashes continues onto the next natural line.
        while (len(line) - len(line.rstrip("\\"))) % 2:
            if index == len(lines):
                raise PropertiesError(label + " line " + str(index) + " ends the file with a continuation backslash. "
                                      "Remove it or finish the value, then start again.")
            logical += line[:-1]
            line = lines[index].lstrip(PROPERTY_WHITESPACE)
            index += 1
        logical += line
        key_end = value_start = len(logical)
        separator = escaped = False
        for position, char in enumerate(logical):
            if not escaped and char in "=:":
                key_end, value_start, separator = position, position + 1, True
                break
            if not escaped and char in PROPERTY_WHITESPACE:
                key_end, value_start = position, position + 1
                break
            escaped = char == "\\" and not escaped
        while value_start < len(logical):
            char = logical[value_start]
            if char not in PROPERTY_WHITESPACE:
                if separator or char not in "=:":
                    break
                separator = True
            value_start += 1
        result[property_text(logical[:key_end], label, number)] = property_text(logical[value_start:], label, number)
    return result


def properties(path):
    """Read a properties file as Minecraft's Settings.loadFromFile does, or refuse it before anything changes."""
    if not path.exists():
        return {}
    data = path.read_bytes()
    # Minecraft decodes the whole file as strict UTF-8 (no BOM removal) and
    # falls back to ISO-8859-1 only when that decoding fails, then applies
    # Properties.load(Reader) to the text.
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        text = data.decode("latin-1")
    return parse_properties(text, path.name)


def property_escape(text, key):
    """Escape like Properties.store with ASCII output, so every reader sees the same text."""
    if not isinstance(text, str):
        raise PropertiesError("Properties keys and values must be text.")
    result = []
    for index, char in enumerate(text):
        code = ord(char)
        if char == " ":
            result.append("\\ " if key or index == 0 else " ")
        elif char in "\\=:#!":
            result.append("\\" + char)
        elif char in PROPERTY_SAVE_ESCAPES:
            result.append(PROPERTY_SAVE_ESCAPES[char])
        elif 0x20 <= code <= 0x7e:
            result.append(char)
        else:
            units = char.encode("utf-16-be", "surrogatepass")
            result.extend("\\u%02X%02X" % (units[i], units[i + 1]) for i in range(0, len(units), 2))
    return "".join(result)


def render_properties(values):
    return "".join(property_escape(key, True) + "=" + property_escape(value, False) + "\n"
                   for key, value in values.items())


def require_plain_properties(path):
    """Refuse a settings file the launcher could only rewrite by replacing a link or non-file."""
    if path.is_symlink():
        raise PropertiesError(path.name + " is a symbolic link. The launcher will not rewrite through it or replace it; "
                              "replace the link with a regular file containing your settings, then start again.")
    if path.exists() and not path.is_file():
        raise PropertiesError(path.name + " is not a regular file. Replace it with a regular settings file, then start again.")


def write_properties(path, values):
    """Atomically replace a properties file after proving Java will read back the same values."""
    require_plain_properties(path)
    text = render_properties(values)
    if parse_properties(text, path.name) != dict(values):
        raise PropertiesError(path.name + " could not be written without changing its values; the original file was kept.")
    mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else 0o600
    temporary = None
    try:
        with tempfile.NamedTemporaryFile("wb", dir=path.parent, prefix=path.name + ".",
                                         suffix=".tmp", delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(text.encode("ascii"))
            stream.flush()
            os.fsync(stream.fileno())
        temporary.chmod(mode)
        os.replace(temporary, path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def configure(args, root=ROOT):
    fabric = root / "fabric"
    geyser = root / "geyser"
    propfile = fabric / "server.properties"
    # Interpret and validate before creating folders or rewriting anything.
    require_plain_properties(propfile)
    props = properties(propfile)
    community.world_folder(root, props)
    (fabric / "config").mkdir(parents=True, exist_ok=True)
    (geyser / "custom_mappings").mkdir(parents=True, exist_ok=True)
    for key, value in {
        "motd": "Infinity Armor - Java + Bedrock", "gamemode": "survival",
        "difficulty": "normal", "view-distance": "8", "simulation-distance": "6",
        "max-players": "10", "level-name": "world", "enable-rcon": "false", "allow-flight": "true",
    }.items():
        props.setdefault(key, value)
    level_name = props["level-name"]
    props.update({"server-port": str(args.java_port), "server-ip": args.bind,
                  "online-mode": "true", "enforce-secure-profile": "false"})
    community_settings = getattr(args, "community", None)
    if community_settings is not None:
        community.configure(root, props, community_settings)
    if props["level-name"] != level_name:
        raise RuntimeError("Launcher settings must not change level-name; server.properties was kept.")
    write_properties(propfile, props)
    autohost = fabric / "config/polymer/auto-host.json"
    autohost.parent.mkdir(parents=True, exist_ok=True)
    if not autohost.exists():
        autohost.write_text(json.dumps({"enabled": True, "required": False, "mod_override": False,
            "type": "polymer:automatic", "settings": {}, "resource_pack_status_dialog": False,
            "message": "Download Infinity Armor's textures for this shared world."}, indent=2) + "\n")
    # This config is launcher-managed; extra server gameplay settings live in server.properties.
    webrtc_port = args.bedrock_port + 1 if args.bedrock_port < 65535 else args.bedrock_port - 1
    stun_discovery = "false" if args.bind in ("127.0.0.1", "::1", "localhost") else "true"
    (geyser / "config.yml").write_text(
        "config-version: 12\n"
        "bedrock:\n  address: " + json.dumps(args.bind) + "\n  port: " + str(args.bedrock_port)
        + "\n  webrtc-port: " + str(webrtc_port) + "\n  transport: both\n"
        "  signaling:\n    mode: builtin\n    stun-discovery: " + stun_discovery + "\n"
        "java:\n  address: 127.0.0.1\n  port: " + str(args.java_port) + "\n  auth-type: floodgate\n"
        "gameplay:\n  enable-custom-content: true\n  force-resource-packs: true\n  server-name: "
        + json.dumps(community_settings["server_name"] if community_settings else "Infinity Armor") + "\n"
        "advanced:\n  floodgate-key-file: key.pem\n"
        "motd:\n  primary-motd: " + json.dumps(community_settings["server_name"] if community_settings else "Infinity Armor")
        + "\n  secondary-motd: Shared Java + Bedrock world\n  passthrough-player-counts: true\n  max-players: " + str(int(props["max-players"])) + "\n"
    )


def accept_eula(flag, root=ROOT):
    file = root / "fabric/eula.txt"
    if properties(file).get("eula", "").lower() == "true":
        return
    if not flag:
        if not sys.stdin.isatty():
            raise RuntimeError("Read " + EULA_URL + " and rerun with --accept-eula if you agree.")
        print("Minecraft requires you to accept its EULA: " + EULA_URL)
        if input('Type "agree" to accept and start, or anything else to cancel: ').strip().lower() != "agree":
            raise RuntimeError("Cancelled; the Minecraft EULA was not accepted.")
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text("# Accepted by the person running this launcher.\neula=true\n")


def java_command(explicit, root=ROOT, install=False):
    choices = [explicit, os.environ.get("INFINITY_JAVA")]
    if os.environ.get("JAVA_HOME"):
        choices.append(str(Path(os.environ["JAVA_HOME"]) / "bin/java"))
    if sys.platform == "darwin":
        result = subprocess.run(["/usr/libexec/java_home", "-v", "25+"], capture_output=True, text=True)
        if result.returncode == 0:
            choices.append(str(Path(result.stdout.strip()) / "bin/java"))
    managed = java_in(root / ".runtime/java")
    if managed:
        choices.append(str(managed))
    choices.append(shutil.which("java"))
    for java in filter(None, choices):
        try:
            result = subprocess.run([java, "-version"], capture_output=True, text=True, timeout=15)
            match = re.search(r'version "(\d+)', result.stderr + result.stdout)
            if result.returncode == 0 and match and int(match[1]) >= 25:
                return java
        except (OSError, subprocess.SubprocessError):
            pass
        if explicit:
            break
    if install and not explicit:
        return java_command(install_java(root, fetch, emit), root)
    raise RuntimeError("Java 25 or newer is required. Open Start-Mac.command/start.bat for automatic setup, or use --java /path/to/java.")


class Service:
    def __init__(self, name, command, cwd, ready_text, stop_command="stop", join_rules=None, lease_fd=None):
        self.name = name
        self.stop_command = stop_command
        self.join_rules = join_rules
        self.send_lock = threading.Lock()
        self.ready = threading.Event()
        self.world_save_failure = threading.Event()
        self.output_drained = threading.Event()
        self.failed_sinks = set()
        self.log = (cwd / "launcher.log").open("w", encoding="utf-8")
        self.process = None
        try:
            # On POSIX, keep the cooperative launcher lease alive if this
            # parent exits before a child has bound its ports or world lock.
            inherited = {"pass_fds": (lease_fd,)} if os.name == "posix" and lease_fd is not None else {}
            self.process = subprocess.Popen(command, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", bufsize=1,
                start_new_session=(os.name != "nt"), **inherited)
            self.thread = threading.Thread(target=self.read_output, args=(ready_text,), daemon=True)
            self.thread.start()
        except BaseException:
            try:
                if self.process is not None:
                    if self.process.poll() is None:
                        self.process.terminate()
                    try:
                        self.process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        self.process.kill()
                        self.process.wait(timeout=10)
            finally:
                if self.process is not None:
                    for stream in (self.process.stdin, self.process.stdout):
                        if stream is not None:
                            try:
                                stream.close()
                            except OSError:
                                pass
                try:
                    self.log.close()
                except OSError:
                    pass
            raise

    def _deliver_output(self, message, log_line=None):
        """Keep a broken optional sink from abandoning the child's stdout pipe."""
        failures = []
        sinks = (("file", lambda: (self.log.write(log_line), self.log.flush())),
                 ("terminal", lambda: print(message, flush=True)),
                 ("panel", lambda: OUTPUT(message)))
        for name, write in sinks:
            if name in self.failed_sinks or (name == "file" and log_line is None) or (name == "panel" and not OUTPUT):
                continue
            try:
                write()
            except Exception:
                self.failed_sinks.add(name)
                failures.append(name)
        return failures

    def _publish_output(self, message, log_line=None):
        failures = self._deliver_output(message, log_line)
        while failures:
            name = failures.pop(0)
            diagnostic = "[" + self.name + "] " + name.capitalize() + " logging failed; continuing to drain server output."
            # Mark failed sinks before reporting, and handle another diagnostic
            # sink failure iteratively rather than recursively.
            failures.extend(self._deliver_output(diagnostic, diagnostic + "\n"))

    def read_output(self, ready_text):
        try:
            for line in self.process.stdout:
                if ready_text in line:
                    self.ready.set()
                if self.name == "Java" and WORLD_SAVE_FAILURE.match(line):
                    self.world_save_failure.set()
                self._publish_output("[" + self.name + "] " + line.rstrip(), line)
                if self.join_rules:
                    try:
                        command = self.join_rules.command_for(line)
                        if command and self.send(command):
                            self.join_rules.mark_sent(command)
                            self._publish_output("[Owner rule] Exact joined account ban requested.")
                    except Exception:
                        # Keep draining Java output even if a guard or pipe
                        # fails; a blocked stdout pipe can stall the server.
                        self._publish_output("[Owner rule] Ban could not be sent; check the server console.")
            # Set only after normal EOF; an exception or a reader still blocked
            # on a sink means the final Java output has not been inspected.
            self.output_drained.set()
        finally:
            try:
                self.log.close()
            except Exception:
                if "file" not in self.failed_sinks:
                    self.failed_sinks.add("file")
                    self._publish_output("[" + self.name + "] File logging failed; continuing to drain server output.")
            # The reader owns stdout closure so stopping cannot close a pipe
            # while this thread is still consuming the child's final output.
            try:
                self.process.stdout.close()
            except OSError:
                pass

    def wait_ready(self, timeout=300, cancel=None):
        deadline = time.monotonic() + timeout
        while not self.ready.wait(0.2):
            if cancel is not None and cancel.is_set():
                raise InterruptedError("Startup cancelled")
            if self.process.poll() is not None:
                raise RuntimeError(self.name + " stopped before startup completed. See its launcher.log.")
            if time.monotonic() >= deadline:
                raise RuntimeError(self.name + " startup timed out. See its launcher.log.")

    def send(self, command):
        with self.send_lock:
            if self.process.poll() is None:
                self.process.stdin.write(command + "\n")
                self.process.stdin.flush()
                return True
        return False

    def stop(self):
        """Return False when a child did not exit in response to our stop command.

        Java also returns False for recognized save errors or incomplete output.
        A True result is only limited evidence, not proof of a successful save.
        """
        controlled = False
        try:
            if self.process.poll() is None:
                try:
                    if self.send(self.stop_command):
                        controlled = self.process.wait(timeout=45) == 0
                except (BrokenPipeError, OSError, subprocess.TimeoutExpired):
                    if self.process.poll() is None:
                        self.process.terminate()
                        try:
                            self.process.wait(timeout=10)
                        except subprocess.TimeoutExpired:
                            self.process.kill()
                            self.process.wait(timeout=10)
        finally:
            if self.process.poll() is not None:
                try:
                    with self.send_lock:
                        self.process.stdin.close()
                except OSError:
                    pass
                if threading.current_thread() is not self.thread:
                    self.thread.join(timeout=5)
        if self.name == "Java" and (not self.output_drained.is_set() or self.world_save_failure.is_set()):
            return False
        return controlled


def copy_bridge_data(root=ROOT):
    source = root / "fabric/crossplay-export"
    for name in ["infinity-items.json", "infinity-blocks.json"]:
        file = source / name
        if not file.is_file():
            raise RuntimeError("Fabric did not export " + name + "; check that the crossplay mod loaded.")
        shutil.copy2(file, root / "geyser/custom_mappings" / name)
    catalogue = source / "infinity-catalogue.json"
    if not catalogue.is_file():
        raise RuntimeError("Fabric did not export infinity-catalogue.json; check that the crossplay mod loaded.")
    shutil.copy2(catalogue, root / "geyser/infinity-catalogue.json")
    key = root / "fabric/config/floodgate/key.pem"
    if not key.is_file():
        raise RuntimeError("Floodgate did not generate its key. See fabric/launcher.log.")
    destination = root / "geyser/key.pem"
    shutil.copy2(key, destination)
    destination.chmod(0o600)


def clear_creative_receipt(root=ROOT):
    folder = root / "geyser/extensions/infinitycreativebridge"
    for name in ("ready.json", "failed.json"):
        (folder / name).unlink(missing_ok=True)


def verify_creative_ready(root=ROOT):
    folder = root / "geyser/extensions/infinitycreativebridge"
    ready = folder / "ready.json"
    if (folder / "failed.json").exists() or not ready.is_file() or ready.stat().st_size > 4_194_304:
        raise RuntimeError("Infinity Creative catalogue did not become ready; see geyser/launcher.log.")
    with ready.open("rb") as stream:
        body = stream.read(4_194_305)
    if len(body) > 4_194_304:
        raise RuntimeError("Infinity Creative readiness receipt is oversized.")
    receipt = json.loads(body)
    lock = json.loads((root / "dependencies.lock.json").read_text())
    catalogue = root / "geyser/infinity-catalogue.json"
    expected_count = len(json.loads(catalogue.read_text())["items"])
    protocols = receipt.get("protocols")
    if (receipt.get("format_version") != 1 or receipt.get("geyser_sha256") != lock["creative_bridge"]["geyser_sha256"]
            or receipt.get("catalogue_sha256") != sha256(catalogue) or receipt.get("items") != expected_count
            or receipt.get("unowned_primary_and_java_items_unchanged") is not True
            or not isinstance(protocols, dict) or not protocols
            or any(type(count) is not int or count != expected_count for count in protocols.values())):
        raise RuntimeError("Infinity Creative catalogue receipt does not match this startup.")
    return receipt


def wait_creative_ready(service, root=ROOT, cancel=None):
    folder = root / "geyser/extensions/infinitycreativebridge"
    deadline = time.monotonic() + 20

    def check_startup():
        if cancel is not None and cancel.is_set():
            raise InterruptedError("Startup cancelled")
        if service.process is None or service.process.poll() is not None or time.monotonic() >= deadline:
            raise RuntimeError("Infinity Creative catalogue startup did not finish; see geyser/launcher.log.")

    while True:
        # A receipt proves translation readiness, not that the process survived
        # or that the owner still wants this startup to complete.
        check_startup()
        if (folder / "ready.json").exists() or (folder / "failed.json").exists():
            break
        time.sleep(.05)
    receipt = verify_creative_ready(root)
    check_startup()
    return receipt


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--setup", action="store_true", help="Download pinned dependencies without starting or accepting the EULA")
    parser.add_argument("--check", action="store_true", help="Check Java and installed file hashes without starting")
    parser.add_argument("--dashboard", action="store_true", help="Open the local Start/Stop control panel")
    parser.add_argument("--console", action="store_true", help="Use the terminal instead of the control panel")
    parser.add_argument("--no-browser", action="store_true", help="Print the control panel URL without opening a browser")
    parser.add_argument("--accept-eula", action="store_true", help="Accept https://www.minecraft.net/eula")
    parser.add_argument("--java", help="Java 25+ executable")
    parser.add_argument("--memory", default="2G", help="Java world heap, e.g. 2G or 4G; Geyser uses up to 512M")
    parser.add_argument("--java-port", type=int, default=25565)
    parser.add_argument("--bedrock-port", type=int, default=19132)
    parser.add_argument("--bind", default="0.0.0.0", choices=["0.0.0.0", "127.0.0.1"], help="All interfaces, or local testing only")
    args = parser.parse_args(argv)
    if not re.fullmatch(r"[1-9][0-9]*[MG]", args.memory, re.I):
        parser.error("--memory must look like 2G or 2048M")
    if not all(1 <= port <= 65535 for port in [args.java_port, args.bedrock_port]):
        parser.error("Ports must be between 1 and 65535")
    return args


def check_ports(args):
    for kind, port, edition in [(socket.SOCK_STREAM, args.java_port, "Java"), (socket.SOCK_DGRAM, args.bedrock_port, "Bedrock")]:
        try:
            with socket.socket(socket.AF_INET, kind) as listener:
                if kind == socket.SOCK_STREAM:
                    # A recently saved world can leave closed TCP connections in
                    # TIME_WAIT. Unix reuse permits restarting, while Windows
                    # needs exclusive binding to avoid sharing a live port.
                    option = getattr(socket, "SO_EXCLUSIVEADDRUSE", socket.SO_REUSEADDR)
                    listener.setsockopt(socket.SOL_SOCKET, option, 1)
                listener.bind((args.bind, port))
                if kind == socket.SOCK_STREAM:
                    listener.listen(1)
        except OSError as error:
            raise RuntimeError(edition + " port " + str(port) + " is already in use or unavailable. Stop the other server or choose a different port in Settings.") from error


def lan_address():
    candidates = []
    # Prefer a physical interface over a VPN's default route.
    try:
        if sys.platform == "darwin":
            interfaces = subprocess.run(["/usr/sbin/networksetup", "-listallhardwareports"], capture_output=True, text=True, timeout=4)
            for interface in re.findall(r"Device: (en[0-9]+)", interfaces.stdout):
                result = subprocess.run(["/usr/sbin/ipconfig", "getifaddr", interface], capture_output=True, text=True, timeout=2)
                if result.returncode == 0:
                    candidates.append(result.stdout.strip())
        elif sys.platform.startswith("linux") and shutil.which("ip"):
            result = subprocess.run(["ip", "-j", "-4", "addr"], capture_output=True, text=True, timeout=4)
            for interface in json.loads(result.stdout):
                if interface.get("operstate") == "UP" and not re.match(r"(?:lo|tun|tap|wg|docker|br|veth|virbr|tailscale)", interface["ifname"]):
                    candidates.extend(info["local"] for info in interface.get("addr_info", []) if info.get("scope") == "global")
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    try:
        candidates.extend(socket.gethostbyname_ex(socket.gethostname())[2])
    except OSError:
        pass
    try:
        # UDP connect selects a route but sends no packet.
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.connect(("192.0.2.1", 9))
            candidates.append(probe.getsockname()[0])
    except OSError:
        pass
    networks = [ipaddress.ip_network(n) for n in ("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12")]
    for candidate in candidates:
        try:
            if any(ipaddress.ip_address(candidate) in network for network in networks):
                return candidate
        except ValueError:
            pass
    return ""


def join_addresses(args):
    address = "127.0.0.1" if args.bind == "127.0.0.1" else lan_address()
    return {"host": address, "java": address + ":" + str(args.java_port) if address else "",
            "local_java": "localhost:" + str(args.java_port), "bedrock_port": args.bedrock_port,
            "local_only": args.bind == "127.0.0.1"}


def create_launcher_lock(path):
    descriptor = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    try:
        if os.name == "posix":
            import fcntl
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return descriptor
    except BaseException:
        # Leave the created entry for review rather than expose an unguarded
        # replacement when the platform cannot establish this lease.
        os.close(descriptor)
        raise


def acquire_launcher_lock(args, root):
    """Never replace evidence left by an interrupted launcher or backup."""
    path = root / "launcher.lock"
    try:
        return create_launcher_lock(path)
    except FileExistsError as error:
        raise RuntimeError(UNRESOLVED_LAUNCHER_LOCK) from error


UNRESOLVED_LAUNCHER_LOCK = (
    "launcher.lock exists. A launcher or backup may still be running or may have stopped unexpectedly. "
    "Keep the world stopped and retain the lock for host review."
)


def check_launcher_lock(args, root):
    """Refuse dashboard startup without removing any existing lock evidence."""
    path = root / "launcher.lock"
    try:
        path.lstat()
    except FileNotFoundError:
        return
    except OSError as error:
        raise RuntimeError("The launcher lock could not be checked; keep the world stopped for host review.") from error
    raise RuntimeError(UNRESOLVED_LAUNCHER_LOCK)


def verify_launcher_lock_entry(path, descriptor):
    """Reject an observed replacement; this cannot exclude another writer."""
    try:
        held = os.fstat(descriptor)
        current = path.lstat()
    except OSError as error:
        raise RuntimeError("The launcher lock changed or could not be checked; keep the world stopped for host review.") from error
    if (not stat.S_ISREG(held.st_mode) or not stat.S_ISREG(current.st_mode)
            or held.st_nlink != 1 or current.st_nlink != 1
            or (held.st_dev, held.st_ino) != (current.st_dev, current.st_ino)):
        raise RuntimeError("The launcher lock changed; keep the world stopped and retain the evidence for host review.")


def run_server(args, stop_requested=None, on_ready=None, root=ROOT, console=True, on_console_ready=None):
    stop_requested = stop_requested or threading.Event()
    # An exclusive lock prevents two launchers from changing files under a running world.
    lock_path = root / "launcher.lock"
    lock_fd = acquire_launcher_lock(args, root)
    services = []
    spawn_may_be_untracked = False
    unexpected_session = False
    cancelled_after_launch = False
    lock_prepared = False
    world_work = None
    try:
        pid = str(os.getpid()).encode("ascii")
        if os.write(lock_fd, pid) != len(pid):
            raise OSError("Could not write the complete launcher lock owner")
        # Complete the available file and directory flushes before recovery,
        # backup, setup or either child can touch the world. These requests do
        # not establish writer exclusion or prove power-loss durability.
        community.flush_descriptor(lock_fd)
        if community.DIRECTORY_SYNC:
            community.sync_directory(root)
        verify_launcher_lock_entry(lock_path, lock_fd)
        lock_prepared = True
        check_ports(args)
        # Interpret both Java properties files before recovery, backup or setup
        # changes anything, so a malformed file cannot select the wrong world.
        require_plain_properties(root / "fabric/server.properties")
        startup_properties = properties(root / "fabric/server.properties")
        community.world_folder(root, startup_properties)
        properties(root / "fabric/eula.txt")
        # Recover first so the startup ZIP represents the complete stopped save,
        # rather than a partially archived world from an interrupted refresh.
        # Recovery only completes that earlier transaction; it never starts one.
        world_work = "interrupted terrain recovery"
        world_refresh.recover(root, emit, lock_fd)
        world_work = "startup backup"
        backup_name = community.backup(root, startup_properties, locked=True, lease_fd=lock_fd)
        world_work = None
        if backup_name and community.DIRECTORY_SYNC:
            emit("World backed up before startup: backups/" + backup_name)
        elif backup_name:
            emit("World backup saved before startup: backups/" + backup_name + "; " + community.UNCONFIRMED_BACKUP_NOTE + ".")
        if stop_requested.is_set():
            return
        emit("Preparing your shared world. First setup can take a few minutes.")
        java = java_command(args.java, root, install=True)
        if stop_requested.is_set():
            return
        setup(root)
        if stop_requested.is_set():
            return
        accept_eula(args.accept_eula, root)
        configure(args, root)
        join_rules = owner_rules.load(root)
        # Existing worlds, regions, POI, entities and player/mod data are kept
        # as saved; a legacy refresh policy is reported but not acted on.
        world_refresh.startup_check(root, emit)
        if stop_requested.is_set():
            return
        for name in ["infinity-items.json", "infinity-blocks.json", "infinity-catalogue.json"]:
            (root / "fabric/crossplay-export" / name).unlink(missing_ok=True)
        # A failed constructor may have started a child before losing its
        # handle. Retain the lease entry unless every attempted child is tracked.
        spawn_may_be_untracked = True
        fabric = Service("Java", [java, "-Xms512M", "-Xmx" + args.memory,
            "-jar", "fabric-server-launch.jar", "nogui"], root / "fabric", "[Infinity] Community and crossplay ready.",
            join_rules=join_rules, lease_fd=lock_fd)
        services.append(fabric)
        spawn_may_be_untracked = False
        fabric.wait_ready(cancel=stop_requested)
        copy_bridge_data(root)
        clear_creative_receipt(root)
        spawn_may_be_untracked = True
        geyser = Service("Bedrock", [java, "-Xms128M", "-Xmx512M", "-jar", "Geyser-Standalone.jar", "--nogui"],
            root / "geyser", "Started Geyser on", stop_command="geyser stop", lease_fd=lock_fd)
        services.append(geyser)
        spawn_may_be_untracked = False
        geyser.wait_ready(120, cancel=stop_requested)
        wait_creative_ready(geyser, root, stop_requested)
        if on_console_ready:
            on_console_ready(fabric.send)
        addresses = join_addresses(args)
        emit("\nShared world ready. Java: " + (addresses["java"] or addresses["local_java"]) + "; Bedrock: " + (addresses["host"] or "check your LAN IP") + ", port " + str(args.bedrock_port))
        emit("Keep the launcher open. Save & Stop in the panel, or Ctrl+C here, saves the world.")
        if on_ready:
            on_ready(addresses)

        def read_console():
            for line in sys.stdin:
                command = line.strip()
                if command.lower() == "stop":
                    stop_requested.set()
                    return
                if command:
                    try:
                        fabric.send(command)
                    except (BrokenPipeError, OSError):
                        return

        if console:
            threading.Thread(target=read_console, daemon=True).start()
        while not stop_requested.wait(0.5):
            for service in services:
                if service.process.poll() is not None:
                    raise RuntimeError(service.name + " stopped; shutting down the other service.")
    except KeyboardInterrupt as error:
        if world_work is not None:
            unexpected_session = True
            raise RuntimeError("Interrupted during " + world_work + "; retain launcher.lock for host review.") from error
        emit("\nSaving and stopping...")
    except InterruptedError as error:
        if world_work is not None:
            unexpected_session = True
            raise RuntimeError("Interrupted during " + world_work + "; retain launcher.lock for host review.") from error
        cancelled_after_launch = bool(services) or spawn_may_be_untracked
        unexpected_session = cancelled_after_launch
        emit("Startup cancelled; stopping any running services...")
    except BaseException:
        unexpected_session = world_work is not None or bool(services) or spawn_may_be_untracked
        raise
    finally:
        try:
            stop_error = None
            stop_unconfirmed = False
            for service in reversed(services):
                try:
                    if service.stop() is False:
                        stop_unconfirmed = True
                except BaseException as error:
                    # Still try to stop the other tracked child. Keep the lock
                    # and propagate the first failure after those attempts.
                    if stop_error is None:
                        stop_error = error
            if stop_error is not None:
                raise stop_error
            if any(service.process.poll() is None for service in services):
                raise RuntimeError("A server process did not stop; keep the world stopped and retain launcher.lock for host review.")
            if stop_unconfirmed and not unexpected_session:
                raise RuntimeError("A server process did not stop normally, its output could not be fully read, or a world save failure was observed; keep the world stopped and retain launcher.lock for host review.")
            if cancelled_after_launch:
                raise RuntimeError("Startup was cancelled after a server process started; retain launcher.lock for host review.")
            # Preserve a changed entry or one associated with a child whose
            # startup could not be fully tracked. Process exit is not proof of
            # a successful Minecraft entity save.
            if lock_prepared and not spawn_may_be_untracked and not unexpected_session:
                try:
                    current = lock_path.lstat()
                except FileNotFoundError:
                    pass
                else:
                    held = os.fstat(lock_fd)
                    if (current.st_dev, current.st_ino) == (held.st_dev, held.st_ino):
                        lock_path.unlink()
        finally:
            os.close(lock_fd)


def main(argv=None):
    args = parse_args(argv)
    if args.check:
        java = java_command(args.java)
        lock = json.loads((ROOT / "dependencies.lock.json").read_text())
        missing = [entry["path"] for entry in lock["downloads"] + lock["bundled"]
                   if not (ROOT / entry["path"]).is_file() or sha256(ROOT / entry["path"]) != entry["sha256"]]
        if missing:
            raise RuntimeError("Missing/changed files; run --setup: " + ", ".join(missing))
        emit("Java OK: " + java + "\nAll pinned files verified. No server was started.")
        return
    if args.setup:
        check_launcher_lock(args, ROOT)
        setup()
        java_command(args.java, install=True)
        emit("Setup complete. Open the launcher to start. No EULA was accepted.")
        return
    if args.dashboard and not args.console:
        from dashboard import serve
        serve(sys.modules[__name__], args)
    else:
        run_server(args)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, ValueError) as error:
        print("Error: " + str(error), file=sys.stderr)
        sys.exit(1)
