"""Serial-bound ADB transport and reversible device setup for physical-phone runs."""
from __future__ import annotations

import fcntl
import hashlib
import os
import re
import subprocess
import tempfile
import time
import zipfile
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from pathlib import Path, PurePosixPath
from shlex import quote
from typing import BinaryIO


class DeviceError(RuntimeError):
    pass


def _run(argv: list[str], label: str, *, timeout: float, data: bytes | None = None,
         output: BinaryIO | None = None) -> str:
    # argv and either output stream can contain private automation parameters.
    if timeout <= 0:
        raise DeviceError(f"{label} timed out")
    try:
        result = subprocess.run(argv, input=data, stdin=subprocess.DEVNULL if data is None else None,
                                stdout=output if output is not None else subprocess.PIPE,
                                stderr=subprocess.PIPE, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise DeviceError(f"{label} timed out") from None
    except (OSError, ValueError):
        raise DeviceError(f"Cannot execute {label}") from None
    if result.returncode:
        reason = re.search(rb"(?m)^autoplay: ([^\r\n]{1,160})$|\bINSTALL_FAILED_[A-Z_]+", result.stderr)
        if reason:
            raise DeviceError(reason[0].decode('utf-8', errors='replace'))
        raise DeviceError(f"{label} failed (exit {result.returncode})")
    return result.stdout.decode("utf-8", errors="replace") if output is None else ""


_PROBE = """am get-current-user && settings get secure android_id &&
getprop | grep -E '^\\[ro\\.(boot\\.|kernel\\.qemu|serialno|product\\.|hardware|build\\.)'"""


def _identity(probe: str) -> tuple[str, ...]:
    user, _, rest = probe.partition("\n")
    android_id, _, properties = rest.partition("\n")
    # run-as without --user addresses user 0. Never drive another user's launcher.
    if user != "0" or not re.fullmatch(r"[0-9a-fA-F]{1,16}", android_id):
        raise DeviceError("Cannot identify Android owner user; select the owner on the phone")
    props = dict(re.findall(r"^\[([^]]+)\]: \[(.*)\]$", properties, re.M))
    fingerprint = props.get("ro.build.fingerprint", "")
    hardware = props.get("ro.hardware", "")
    descriptors = " ".join(props.get(k, "") for k in (
        "ro.hardware", "ro.boot.hardware", "ro.product.name", "ro.product.model",
        "ro.product.device", "ro.product.manufacturer", "ro.build.fingerprint", "ro.build.characteristics"))
    if (not hardware or not fingerprint or props.get("ro.boot.qemu.avd_name")
            or any(props.get(k, "0") != "0" for k in ("ro.kernel.qemu", "ro.boot.qemu"))
            or re.search(r"emulator|ranchu|goldfish|generic|sdk_gphone|google_sdk|cuttlefish|"
                         r"vsoc_|genymotion|vbox|bluestacks|noxplayer", descriptors, re.I)
            or "arm64-v8a" not in props.get("ro.product.cpu.abilist", "").split(",")):
        raise DeviceError("Select a physical arm64 Android device, not an emulator")
    return android_id, props.get("ro.serialno", ""), props.get("ro.boot.serialno", ""), hardware, fingerprint


def _validate_importer(apk: Path, package: str, badging: str) -> None:
    if not re.search(rf"^package: name='{re.escape(package)}'", badging, re.M):
        raise DeviceError("APK package does not match the selected application")
    if (not re.search(r"^launchable-activity: name='com\.godot\.game\.GameSettingsActivity'", badging, re.M)
            or not re.search(r"^application-debuggable$", badging, re.M)):
        raise DeviceError("Expected a debuggable STS2 launcher APK")
    try:
        with zipfile.ZipFile(apk) as archive:
            if (not archive.getinfo("assets/bootstrap.pck").file_size
                    or any(entry.filename.startswith("assets/payload/") and not entry.is_dir()
                           for entry in archive.infolist())):
                raise DeviceError("Expected the importer APK without an embedded payload")
    except KeyError:
        raise DeviceError("Missing STS2 launcher bootstrap asset") from None
    except zipfile.BadZipFile:
        raise DeviceError("Invalid APK archive") from None


def _importer_hash(apk: Path, package: str) -> str:
    if not apk.is_file() or apk.suffix.lower() != ".apk":
        raise DeviceError("An existing importer APK is required")
    loader = Path(__file__).resolve().parents[2] / "env/load-local-config.sh"
    inspect = '''set -e
source "$1"
sts2_load_dotenv >/dev/null
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
aapt="${sdk}/build-tools/35.0.0/aapt"
if [[ ! -x "$aapt" ]]; then aapt=aapt; fi
exec "$aapt" dump badging "$2"'''
    badging = _run(["bash", "-c", inspect, "bash", str(loader), str(apk)],
                   "APK inspection (Android Build Tools aapt)", timeout=15)
    try:
        _validate_importer(apk, package, badging)
        digest = hashlib.sha256()
        buffer = memoryview(bytearray(1024 * 1024))
        with apk.open("rb") as stream:
            while count := stream.readinto(buffer):
                digest.update(buffer[:count])
        return digest.hexdigest()
    except OSError:
        raise DeviceError("Cannot read the importer APK") from None


def _resume_importer(stream: BinaryIO, size: int, remote: str) -> int:
    """Resume at the exact received byte, even when SSH failed mid-chunk."""
    metadata = remote.split()
    if len(metadata) < 2 or not metadata[0].isdigit() or int(metadata[0]) > size:
        raise DeviceError("Invalid partial APK length")
    offset = int(metadata[0])
    prefix = hashlib.sha256()
    while stream.tell() < offset:
        chunk = stream.read(min(1024 * 1024, offset - stream.tell()))
        if not chunk:
            raise DeviceError("APK changed during upload")
        prefix.update(chunk)
    if prefix.hexdigest() != metadata[1]:
        raise DeviceError("Device APK prefix does not match; refusing to append")
    return offset


def _base_apk(packages: str, package: str) -> str | None:
    # pm filters on substrings, and Android's installation directories can contain '='.
    for line in packages.splitlines():
        path, sep, name = line.removeprefix("package:").rpartition("=")
        if not sep or not line.startswith("package:/") or not path.endswith(".apk"):
            raise DeviceError("Cannot identify installed base APK")
        if name == package:
            return path
    return None


def _locked(policy: str, trust: str = '') -> bool:
    showing = re.findall(r"^\s*(?:showing|mIsShowing|mShowingLockscreen|mKeyguardShowing)=(true|false)\b",
                         policy, re.M)
    if not showing:
        raise DeviceError("Cannot verify Android keyguard state")
    if "true" not in showing and not re.search(r"\b(?:inputRestricted|mInputRestricted)=true\b", policy):
        return False
    secure = set(re.findall(r"^\s*(?:secure|mKeyguardSecure)=(true|false)\b", policy, re.M))
    # Newer Android omits 'secure' from KeyguardServiceDelegate. Require an
    # explicit unlocked *current* owner from TrustManager, never a secondary user.
    if not secure and re.search(r'\(id=0,.*\(current\):.*\bdeviceLocked=(?:0|false)\b', trust):
        secure = {'false'}
    if secure != {"false"} or re.search(r'\b(?:mSimSecure|simSecure)=true\b', policy):
        raise DeviceError("Secure or unknown lock screen; unlock the phone manually")
    return True


_DISPLAY = '''dumpsys power && { dumpsys display | grep -m 1 'mScreenState=' || [ "$?" = 1 ]; }'''


def _display_matches(dump: str, awake: bool) -> bool:
    wake = re.search(r"\bmWakefulness=(\w+)", dump)
    screen = re.search(r"\b(?:Display Power: state|mScreenState)=(\w+)", dump)
    if not wake or not screen:
        raise DeviceError("Cannot verify Android display power state")
    if awake:
        return wake[1] == "Awake" and screen[1] == "ON"
    return wake[1] in ("Asleep", "Dozing") and screen[1] in ("OFF", "DOZE", "DOZE_SUSPEND")


def _focused(windows: str, package: str, activity: str) -> bool:
    focus = re.search(r"^\s*mCurrentFocus=Window\{\S+\s+u0\s+([^\s}]+)", windows, re.M)
    return focus is not None and focus[1] == f"{package}/com.godot.game.{activity}"


def _battery(dump: str) -> tuple[int, float]:
    values = {name: int(value) for name, value in re.findall(
        r"^\s*(level|scale|temperature):\s*(-?\d+)\s*$", dump, re.M)}
    if not (0 <= values.get("level", -1) <= values.get("scale", 0)
            and values.get("scale", 0) > 0 and "temperature" in values):
        raise DeviceError("Cannot read battery level and temperature")
    return 100 * values["level"] // values["scale"], values["temperature"] / 10


@contextmanager
def _artifact(dest: Path) -> Iterator[BinaryIO]:
    try:
        dest.parent.mkdir(parents=True, exist_ok=True)
        out = tempfile.NamedTemporaryFile(dir=dest.parent, delete=False)
        temp = Path(out.name)
        try:
            with out:
                yield out
            temp.replace(dest)
        finally:
            temp.unlink(missing_ok=True)
    except OSError:
        raise DeviceError("Cannot save local device artifact") from None


class Device:
    def __init__(self, serial: str, package: str):
        if (not re.fullmatch(r"[A-Za-z0-9_.:\[\]%-]+", serial) or serial.startswith("-")
                or serial.lower().startswith("emulator-")):
            raise DeviceError("Specify an explicit physical ADB serial")
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", package):
            raise DeviceError("Invalid Android package name")
        self.serial = serial
        self.package = package
        self.adb = ["adb", "-s", serial]
        self._pin: tuple[str, ...] | None = None
        self._connected = False

    @contextmanager
    def lock(self) -> Iterator[None]:
        root = Path.home() / ".cache/sts2-autoplay"
        try:
            root.mkdir(mode=0o700, parents=True, exist_ok=True)
            handle = (root / (hashlib.sha256(self.serial.encode()).hexdigest() + ".lock")).open("a")
        except OSError:
            raise DeviceError("Cannot open the device lock") from None
        # Do not unlink on release: competing terminals must always see the same inode.
        with handle:
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                raise DeviceError("Cannot lock device; another run may be active") from None
            yield

    def _verify(self, deadline: float) -> None:
        actual = _run([*self.adb, "get-serialno"], "ADB serial check (connect and authorize the phone)",
                      timeout=deadline - time.monotonic())
        if actual.strip() != self.serial:
            raise DeviceError("ADB did not select the exact requested serial")
        probe = _run([*self.adb, "shell", "-T", _PROBE], "Authorized device check",
                     timeout=deadline - time.monotonic())
        identity = _identity(probe)
        if self._pin is not None and self._pin != identity:
            raise DeviceError("Device identity changed; refusing to continue")
        self._pin = identity
        self._connected = True

    def connect(self) -> None:
        self._connected = False
        self._verify(time.monotonic() + 15)

    def reconnect(self, seconds: int) -> None:
        if self._pin is None:
            raise DeviceError("No previously verified device to reconnect")
        self._connected = False
        deadline = time.monotonic() + seconds
        _run([*self.adb, "wait-for-device"], "Waiting for the same device", timeout=seconds)
        self._verify(deadline)

    def _adb(self, args: list[str], label: str, *, timeout: float,
             data: bytes | None = None, output: BinaryIO | None = None) -> str:
        if not self._connected:
            raise DeviceError("Verify device identity before issuing ADB commands")
        return _run([*self.adb, *args], label, timeout=timeout, data=data, output=output)

    def shell(self, command: str, *, data: bytes | None = None, timeout: float = 15) -> str:
        return self._adb(["shell", "-T", command], "ADB shell", timeout=timeout, data=data)

    def _as_app(self, command: str) -> str:
        return f"run-as {self.package} sh -c {quote(command)}"

    def private(self, command: str, *, data: bytes | None = None, timeout: float = 15) -> str:
        return self.shell(self._as_app(command), data=data, timeout=timeout)

    def _capture(self, command: str, dest: Path, timeout: float, *, png: bool = False) -> None:
        # shell -T preserves both binary stdout and the remote exit status (unlike exec-out).
        with _artifact(dest) as out:
            self._adb(["shell", "-T", command], "Screenshot" if png else "Private file pull",
                      timeout=timeout, output=out)
            if png:
                out.seek(0)
                if out.read(8) != b"\x89PNG\r\n\x1a\n":
                    raise DeviceError("Device did not return a PNG screenshot")

    def pull(self, remote: str, dest: Path, *, timeout: float = 120) -> None:
        path = PurePosixPath(remote)
        if path.is_absolute() or not path.parts or ".." in path.parts:
            raise DeviceError("Expected a relative app-private file path")
        source = quote(remote)
        self._capture(self._as_app(f"test -f {source} && cat < {source}"), dest, timeout)

    def screenshot(self, dest: Path) -> None:
        self._capture("screencap -p", dest, 15, png=True)

    def installed_apk(self) -> str | None:
        return _base_apk(self.shell(f"pm list packages -f --user 0 {self.package}"), self.package)

    def _installed_hash(self) -> str | None:
        path = self.installed_apk()
        if path is None:
            return None
        output = self.shell(f"sha256sum < {quote(path)}", timeout=60)
        match = re.fullmatch(r"([a-fA-F0-9]{64})(?:\s+-)?\s*", output)
        if not match:
            raise DeviceError("Cannot verify installed APK digest")
        return match[1].lower()

    def _install_forwarded(self, apk: Path, digest: str) -> None:
        # Do not hold a package-installer session open across a long WAN transfer.
        # The shell UID owns the partial file; never use a path supplied by a MOD.
        path = f'/data/local/tmp/sts2-autoplay-{digest}.part'
        inspect = (f'test ! -L {path} && test -f {path} && stat -c %s {path} '
                   f'&& sha256sum < {path}')
        metadata = self.shell(f'umask 077; if [ ! -e {path} ]; then set -C; : > {path} || exit 1; fi; ' + inspect,
                              timeout=60)
        size = apk.stat().st_size
        with apk.open('rb') as src:
            offset = _resume_importer(src, size, metadata)
            while offset < size:
                chunk = src.read(min(size - offset, 2 * 1024 * 1024))
                if not chunk:
                    raise DeviceError('APK changed during upload')
                self.shell(f'test ! -L {path} && test "$(stat -c %s {path})" = {offset} && cat >> {path}',
                           data=chunk, timeout=90)
                offset += len(chunk)
                print(f'Importer upload: {offset * 100 // size}% ({offset}/{size})', flush=True)
        if self.shell(inspect, timeout=60).split()[:2] != [str(size), digest]:
            raise DeviceError('Incomplete importer transfer; rerun the same command to resume')
        result = self.shell(f'pm install -r -S {size} < {path}', timeout=180)
        if 'Success' not in result:
            raise DeviceError('Android package manager rejected the importer')
        self.shell(f'rm -f {path}')

    def install(self, apk: Path) -> tuple[str, str]:
        apk = apk.absolute()
        expected = _importer_hash(apk, self.package)
        # Historical orientation requests can still name a long-dead GodotApp.
        if re.search(r'(?m)^\s*\* Hist\s+#\d+: ActivityRecord\{[^\n]*\b' + re.escape(self.package)
                     + r'/com\.godot\.game\.GodotApp\b', self.shell('dumpsys activity activities')):
            raise DeviceError('Exit any running game before installing or benchmarking')
        changed = self._installed_hash() != expected
        if changed:
            if os.environ.get('ADB_SERVER_SOCKET'):
                self._install_forwarded(apk, expected)
            else:
                self._adb(["install", "-r", str(apk)], "Importer installation", timeout=180)
            if self._installed_hash() != expected:
                raise DeviceError("Installed importer does not match the local APK")
        try:
            self.private("test -w .")
        except DeviceError:
            raise DeviceError("Cannot access the installed importer with run-as") from None
        return ("installed" if changed else "unchanged"), expected

    def _wait_for(self, command: str, ready: Callable[[str], bool], timeout: float, label: str) -> None:
        deadline = time.monotonic() + timeout
        while (remaining := deadline - time.monotonic()) > 0:
            if ready(self.shell(command, timeout=min(remaining, 5))):
                return
            time.sleep(min(0.3, max(0, deadline - time.monotonic())))
        raise DeviceError(f"Timed out waiting for {label}")

    def wake(self) -> None:
        self.shell("input keyevent KEYCODE_WAKEUP")
        self._wait_for(_DISPLAY, lambda d: _display_matches(d, True), 8, "display on")
        trust = self.shell('dumpsys trust | grep -F "(current)" || :')
        if _locked(self.shell("dumpsys window policy"), trust):
            self.shell("wm dismiss-keyguard")
            self._wait_for("dumpsys window policy", lambda d: not _locked(d, trust), 8, "unlocked screen")

    def keep_awake(self, journal: str, seconds: int) -> None:
        # Also covers wireless ADB on battery. Persist the exact previous value
        # before changing it so recover can undo a lost cable or dead host.
        get = "settings get system screen_off_timeout"
        original = self.shell(get).strip()
        if original != "null" and not re.fullmatch(r"-?\d+", original):
            raise DeviceError("Cannot save original Android screen timeout")
        timeout = min(seconds * 1000, 2147483647)
        if original != "null" and int(original) >= timeout:
            return
        self.private(f"echo {original} > {quote(journal)}")
        if self.shell(f"settings put system screen_off_timeout {timeout} && {get}").strip() != str(timeout):
            raise DeviceError("Could not prevent display timeout")

    def restore_timeout(self, journal: str) -> None:
        original = self.private(f"if [ -f {quote(journal)} ]; then cat {quote(journal)}; fi").strip()
        if not original:
            return
        if original == "null":
            restore = "settings delete system screen_off_timeout"
        elif re.fullmatch(r"-?\d+", original):
            restore = f"settings put system screen_off_timeout {original}"
        else:
            raise DeviceError("Invalid screen timeout journal")
        if self.shell(f"{restore} >/dev/null && settings get system screen_off_timeout").strip() != original:
            raise DeviceError(f"Android screen timeout did not revert (original: {original})")

    def sleep(self) -> None:
        self.shell("input keyevent KEYCODE_SLEEP")
        self._wait_for(_DISPLAY, lambda d: _display_matches(d, False), 8, "display sleep")

    def stop(self) -> None:
        self.shell(f"am force-stop --user 0 {self.package}")

    def home(self) -> None:
        self.shell("input keyevent KEYCODE_HOME")

    def foreground(self, activity: str, timeout: float = 20) -> None:
        self._wait_for('dumpsys window | grep mCurrentFocus= || [ "$?" = 1 ]',
                       lambda d: _focused(d, self.package, activity), timeout, "foreground activity")

    def battery(self) -> tuple[int, float]:
        return _battery(self.shell("dumpsys battery"))
