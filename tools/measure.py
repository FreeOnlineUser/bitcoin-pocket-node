#!/usr/bin/env python3
"""Measure RAM, flash writes, traffic and battery of a pruned Bitcoin Core node on an Android phone, via adb.

    python3 measure.py check [--serial S] [--process libbitcoind]
    python3 measure.py record --out data.jsonl [--serial S] [--every 300] [--days 7] [--process libbitcoind]
    python3 measure.py summarize data.jsonl

`check` is the one-minute test before measuring: it says whether the phone meets the support criterion (Android 9
or newer, ARM64), which sources can be read without root, whether the node is running and whether the phone is
powered by the cable.

Each run of `record` writes a header line (phone, Android, script version, adb command) and then one sample per JSON
line; with `--out` in append mode several runs live in the same file, separated by their headers, and the summary
does not mix the counters of different runs. Each data source is independent: a read denied by permissions (SELinux
can forbid `/proc/diskstats` to the adb shell) becomes a `null` field with the reason in `errors`, not a lost sample.
A real gap (adb missing, phone disconnected) is an `error` line.

The header also carries `every` (seconds between samples) and a hash of the serial, not the serial. The summary gives
the `coverage` (good samples over expected samples, over the calendar of the whole file: the time between one run and
the next also counts as time without samples): `days` is only the time span, it does not say how much was measured.
If the lines do not move forward in time, or an `every` is missing, not positive or above 900 s, the coverage is
`null` and `coverage_reason` says why; `record` refuses `--every` above 900.

Stated limits (not hidden):
- a reboot is recognised by the uptime going down; if it does not go down it is inferred from the boot time
  (t - uptime) or from a sector counter that restarts from zero (`reboots_without_uptime_drop`). A forward jump of the
  computer clock longer than the phone uptime and a reboot that happened in the gap cannot be told apart from
  (t, uptime): the first case inflates the counters of that stretch, so when in doubt look at that number in the
  summary;
- the serial hash is a truncated sha256, without a secret: it does not write the serial in clear, but whoever guesses
  it by trial finds it again. It is not a way to hide the serial;
- the traffic is that of the whole phone (/proc/net/dev), per interface, not only of the node: a figure for the node
  alone needs per-UID access (netstats), which from adb depends on the Android version and is not read here. On some
  phones `rmnet_ipa0` and `rmnet_data0` might count the same traffic twice: not verified, which is why the summary
  also gives the total per interface;
- the writes are the sectors written at the block layer, by the whole phone (/proc/diskstats or, if denied,
  /sys/block/*/stat, or, if both are denied, `pgpgout` from /proc/vmstat, which counts all writes submitted to block
  devices, on some kernels also those to zram, which is RAM, and can overestimate), not only by the node. The source
  is fixed at the first sample of each run and does not change until the next one. They are NOT flash wear: TRIM,
  wear leveling and write amplification sit below this layer;
- the current is not read from adb in a uniform way: the battery is the level (%), the charge counter, the voltage
  and the temperature from `dumpsys battery`. The discharge is computed only between samples with the phone
  unplugged, without reboots, with the level not rising and without long gaps. With adb over a USB cable the phone is
  always powered (and charges, and does not enter Doze): for the battery you need adb over Wi-Fi (`adb tcpip` or
  wireless debugging), and even then the Wi-Fi kept on for adb changes the consumption. Measuring with the cable
  skews the measurement.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import re
import statistics
import subprocess
import sys
import time
from itertools import pairwise
from pathlib import Path, PurePosixPath

SCRIPT_VERSION = 3
SECTOR = 512  # /proc/diskstats counts 512-byte sectors, whatever the disk
RE_DISK = re.compile(r"^(sd[a-z]+|mmcblk\d+|nvme\d+n\d+|vd[a-z]+)$")
RE_PHYSICAL_INTERFACE = re.compile(r"^(wlan\d*|rmnet\w*|ccmni\d*|eth\d*|usb\d*|rndis\d*)$")
# connection errors (the phone is not there): the sample is a gap. The other adb errors (e.g. "Permission denied")
# concern a single source.
RE_CONNECTION = re.compile(r"no devices|offline|unauthorized|more than one|device .* not found|closed|"
                           r"cannot connect|protocol fault|failed to get feature", flags=re.IGNORECASE)
BOOT_TOLERANCE_S = 60  # the boot time (t - uptime) shifts a little because of the clock and adb delays
# Only errors from reading the output: TypeError and KeyError would be bugs in the script and must not be hidden.
READ_ERRORS = (ValueError, IndexError)


class AdbError(RuntimeError):
    """adb is missing, or no phone is connected, or the command failed or gave unusable output."""

    def __init__(self, message: str, connection: bool = False):
        super().__init__(message)
        self.connection = connection


class Adb:
    def __init__(self, command: list[str] | None = None, serial: str | None = None, timeout: int = 30):
        self.command = list(command or ["adb"])
        self.serial = serial
        self.timeout = timeout

    def shell(self, *args: str) -> str:
        argv = [*self.command, *(["-s", self.serial] if self.serial else []), "shell", *args]
        try:
            r = subprocess.run(argv, capture_output=True, text=True, check=False, timeout=self.timeout)
        except FileNotFoundError as e:
            raise AdbError(f"adb not found ({self.command[0]}): install the platform-tools", True) from e
        except subprocess.TimeoutExpired as e:
            raise AdbError(f"adb does not answer within {self.timeout} s", True) from e
        if r.returncode != 0:
            detail = (r.stderr or r.stdout).strip().splitlines()
            text = detail[-1] if detail else f"exit {r.returncode}"
            raise AdbError(f"adb: {text}", bool(RE_CONNECTION.search(text)))
        return r.stdout


# ---------------------------------------------------------------- reading the output of the commands
# Every reader raises AdbError if the output is empty, truncated or not the expected one: never IndexError or ValueError.

def read_meminfo(text: str) -> dict:
    values = {k: int(v) for k, v in re.findall(r"^(\w+):\s+(\d+) kB", text, flags=re.MULTILINE)}
    if "MemTotal" not in values or not ({"MemAvailable", "MemFree"} & values.keys()):
        raise AdbError("/proc/meminfo: MemTotal and MemAvailable missing (empty or truncated output)")
    return {"total_kb": values["MemTotal"], "available_kb": values.get("MemAvailable", values.get("MemFree", 0))}


def read_process(text: str, name: str) -> dict | None:
    """From `ps -A -o PID,RSS,ARGS`: the process whose executable (first argument, without the path) starts with
    `name`, or None. It is not enough for the line to contain the name (`logcat -s libbitcoind` is not the node)."""
    if not re.search(r"^\s*PID\b", text, flags=re.MULTILINE):
        raise AdbError("ps: empty output or no header")
    for line in text.splitlines():
        m = re.match(r"\s*(\d+)\s+(\d+)\s+(\S+)", line)
        if m and PurePosixPath(m.group(3)).name.startswith(name):
            return {"pid": int(m.group(1)), "rss_kb": int(m.group(2))}
    return None


def disks_diskstats(text: str) -> dict[str, int]:
    """Sectors written for each whole disk (the partitions are already included in the disk)."""
    disks: dict[str, int] = {}
    for line in text.splitlines():
        c = line.split()
        if len(c) >= 10 and RE_DISK.match(c[2]):
            disks[c[2]] = int(c[9])
    if not disks:
        raise AdbError("/proc/diskstats: no disk in the output (empty, truncated or denied)")
    return disks


def read_diskstats(text: str) -> int:
    """Sectors written, summed over the whole disks."""
    return sum(disks_diskstats(text).values())


def disks_sysblock(text: str) -> dict[str, int]:
    """Alternative to /proc/diskstats: `/sys/block/<disk>/stat` (field 7 = sectors written), a pair of lines
    "path" and "counters" per disk."""
    lines = [r.strip() for r in text.splitlines() if r.strip()]
    disks: dict[str, int] = {}
    for path, counters in zip(lines[::2], lines[1::2], strict=False):
        name = PurePosixPath(path).parent.name
        c = counters.split()
        if RE_DISK.match(name) and len(c) >= 7:
            disks[name] = int(c[6])
    if not disks:
        raise AdbError("/sys/block/*/stat: no disk in the output (empty, truncated or denied)")
    return disks


def read_sysblock(text: str) -> int:
    return sum(disks_sysblock(text).values())


VMSTAT_PGPGOUT = "pgpgout"  # name of the "disk source" when the writes come from /proc/vmstat
# Read in the Linux source (torvalds/linux, tags v4.19, v5.10, v6.1, v6.6, v6.12; not in the Android kernels, which
# have their own patches): `pgpgout` grows only in `submit_bio()` (block/blk-core.c), in sectors, and /proc/vmstat
# divides it by 2 (mm/vmstat.c, "sectors -> kbytes"). dm and dm-crypt resubmit the bios with generic_make_request
# (v4.19) or submit_bio_noacct (from v5.10), which do not count: dm-crypt encryption is not counted twice. Writes to
# zram (RAM) do count from v6.3, when zram loses `rw_page` and swap goes through submit_bio (mm/page_io.c); up to v6.2
# swap on zram goes through bdev_write_page and does not count. A loop device writes to its file with the file
# functions (drivers/block/loop.c), and the filesystem below rewrites it with its own bios: probably twice (the
# filesystem code was not read).
PGPGOUT_NOTE = ("pgpgout counts all writes submitted to block devices: according to the Linux source (not that of "
                "the Android kernels) it does not count dm-crypt encryption twice, but it counts writes to zram, which "
                "is RAM, from version 6.3, and probably counts those of loop devices twice; it can overestimate")


def disks_vmstat(text: str) -> dict[str, int]:
    """Second alternative, when /proc/diskstats and /sys/block/*/stat are denied (the Android 11 emulator denies both
    to the adb shell): `pgpgout` from /proc/vmstat, the KiB written to block devices by the whole system, converted
    to 512-byte sectors. Limits in PGPGOUT_NOTE and in the comment above."""
    m = re.search(r"^pgpgout\s+(\d+)\s*$", text, flags=re.MULTILINE)
    if not m:
        raise AdbError("/proc/vmstat: pgpgout missing (empty, truncated or denied output)")
    return {VMSTAT_PGPGOUT: int(m.group(1)) * 2}


def read_netdev(text: str) -> dict:
    """Counters per physical interface: {name: {"rx": bytes, "tx": bytes}}."""
    seen, res = False, {}
    for line in text.splitlines():
        if ":" not in line:
            continue
        seen = True
        name, _, rest = line.partition(":")
        c = rest.split()
        if RE_PHYSICAL_INTERFACE.match(name.strip()) and len(c) >= 9:
            res[name.strip()] = {"rx": int(c[0]), "tx": int(c[8])}
    if not seen:
        raise AdbError("/proc/net/dev: empty or truncated output")
    return res


def read_battery(text: str) -> dict:
    fields = dict(re.findall(r"^\s*([\w ]+?):\s*(\S+)\s*$", text, flags=re.MULTILINE))
    if "level" not in fields:
        raise AdbError("dumpsys battery: level missing (empty or truncated output)")
    try:
        status = int(fields["status"]) if "status" in fields else None
        level = int(fields["level"])
        plugged = any(fields.get(k) == "true" for k in ("AC powered", "USB powered", "Wireless powered", "Dock powered"))
        # status 2 = charging, 5 = full: the phone is powered even if a flag is missing
        plugged = plugged or status in (2, 5)
        return {"level": level, "temperature_dc": int(fields.get("temperature", 0)), "plugged": plugged,
                "usb": fields.get("USB powered") == "true", "status": status,
                "voltage_mv": int(fields["voltage"]) if "voltage" in fields else None,
                "charge_uah": int(fields["Charge counter"]) if "Charge counter" in fields else None}
    except ValueError as e:
        raise AdbError(f"dumpsys battery: non-numeric value ({e})") from e


def read_uptime(text: str) -> float:
    try:
        return float(text.split()[0])
    except (IndexError, ValueError) as e:
        raise AdbError("/proc/uptime: empty or truncated output") from e


# ---------------------------------------------------------------- sampling

# ONE single argument: adb joins the arguments with a space and without quotes, and the phone shell would receive
# `sh -c for f in ...`, a syntax error. The text goes as it is to the phone shell.
SYSBLOCK = "for f in /sys/block/*/stat; do echo $f; cat $f; done"


DISK_RETRIES = 3  # samples in a row without readable disks before `record` fixes pgpgout for the run
DISKS_SOURCE = "disks"  # /proc/diskstats or /sys/block/*/stat: the same disks, with the same names


def source_of_writes(disks: dict | None) -> str | None:
    """Which source the writes of a sample come from: `pgpgout` (/proc/vmstat) or the disks; None if not read."""
    if not isinstance(disks, dict) or not disks:
        return None
    return VMSTAT_PGPGOUT if VMSTAT_PGPGOUT in disks else DISKS_SOURCE


def _writes(adb: Adb, source: str | None = None) -> dict[str, int]:
    """Sectors written per disk (a reboot and the deltas are seen disk by disk, not on the sum).

    `source` is the one fixed for the run by the first sample with the writes read. With the disks, a sample in which
    diskstats and /sys/block fail is an error of the writes, not a fallback to `pgpgout`: that counts something else
    and, mixed with the disks, skews the sum. With `pgpgout` only /proc/vmstat is read. With None everything is tried
    in order."""
    def vmstat(reason: str) -> dict[str, int]:
        try:
            return disks_vmstat(adb.shell("cat", "/proc/vmstat"))
        except AdbError as e3:
            if e3.connection:
                raise
            raise AdbError(f"{reason}alternative /proc/vmstat: {e3}") from e3

    if source == VMSTAT_PGPGOUT:
        return vmstat("in this run the source is /proc/vmstat; ")
    try:
        return disks_diskstats(adb.shell("cat", "/proc/diskstats"))
    except AdbError as e:
        if e.connection:
            raise
        try:
            return disks_sysblock(adb.shell(SYSBLOCK))
        except AdbError as e2:
            if e2.connection:
                raise
            if source == DISKS_SOURCE:
                raise AdbError(f"{e}; alternative /sys/block: {e2}; /proc/vmstat is not used: in this run the "
                               "source is the disks") from e2
            return vmstat(f"{e}; alternative /sys/block: {e2}; ")


def sample(adb: Adb, process: str = "libbitcoind", now=time.time, writes_source: str | None = None) -> dict:
    """One sample. Each source is independent: a denied or malformed read gives `null` and the reason in `errors`.
    Raises AdbError if the phone does not answer (connection) or if not even the uptime or any source can be read.
    `writes_source` is the source of the writes fixed for the run (`_writes`); None chooses it now."""
    errors: dict[str, str] = {}

    def source(name: str, reading):
        try:
            return reading()
        except AdbError as e:
            if e.connection:
                raise
            errors[name] = str(e)
        except READ_ERRORS as e:
            errors[name] = f"unreadable output: {e}"
        return None

    t = now()
    uptime = source("uptime", lambda: read_uptime(adb.shell("cat", "/proc/uptime")))
    if uptime is None:
        raise AdbError(f"uptime unreadable: {errors.get('uptime')}")
    ps_read = True
    proc = None
    if (p := source("process", lambda: ("ok", read_process(adb.shell("ps", "-A", "-o", "PID,RSS,ARGS"), process)))) is None:
        ps_read = False
    else:
        proc = p[1]
    disks = source("writes", lambda: _writes(adb, writes_source))
    smp = {
        "t": t, "uptime_s": uptime,
        "ram": source("ram", lambda: read_meminfo(adb.shell("cat", "/proc/meminfo"))),
        "process": proc, "ps_read": ps_read,
        "sectors_written": sum(disks.values()) if disks else None, "sectors_per_disk": disks,
        "network": source("network", lambda: read_netdev(adb.shell("cat", "/proc/net/dev"))),
        "battery": source("battery", lambda: read_battery(adb.shell("dumpsys", "battery"))),
    }
    if not any(smp[k] is not None for k in ("ram", "sectors_written", "network", "battery")):
        raise AdbError(f"no source answers: {errors}")
    if errors:
        smp["errors"] = errors
    return smp


def serial_hash(serial: str | None) -> str | None:
    """The real serial must not go into the data, which may end up shared: a truncated hash is enough to recognise
    the phone."""
    return hashlib.sha256(serial.encode()).hexdigest()[:12] if serial else None


def command_without_serial(command: list[str]) -> str:
    """The adb command as written, but without the serial after `-s` (it would end up in clear in the data)."""
    res, hide = [], False
    for part in command:
        if hide:
            res.append("<serial>")
        elif part.startswith("-s") and len(part) > 2:  # the attached form, `-sSERIAL`, which adb accepts
            res.append("-s<serial>")
        else:
            res.append(part)
        hide = part == "-s"
    return " ".join(res)


def header(adb: Adb, now=time.time, serial: str | None = None, every: float | None = None) -> dict:
    """Which phone the data comes from and how often it is sampled (`every`, seconds: needed to count the expected
    samples). Each property that cannot be read is `null`."""
    def prop(name: str):
        try:
            return adb.shell("getprop", name).strip() or None
        except AdbError:
            return None

    return {"type": "header", "t": now(), "script_version": SCRIPT_VERSION,
            "serial_hash": serial_hash(serial or prop("ro.serialno")), "every": every, "model": prop("ro.product.model"),
            "manufacturer": prop("ro.product.manufacturer"), "android": prop("ro.build.version.release"),
            "sdk": prop("ro.build.version.sdk"), "adb": command_without_serial(adb.command)}


def _delta(before: int, after: int, rebooted: bool) -> tuple[int, bool]:
    """Difference of a counter and whether it was reset. After a reboot the counter restarts from 0: the new value is
    everything that happened since then, even if it is higher than the old one (the stretch up to the last sample is
    lost)."""
    if rebooted or after < before:
        return after, True
    return after - before, False


def _segments(rows: list[dict]) -> tuple[list[dict], list[list[dict]], int]:
    """Splits the rows into segments (one per run of the script). Returns headers, segments of good samples and the
    number of rows with an error."""
    headers, segments, errors = [], [[]], 0
    for r in rows:
        if r.get("type") == "header":
            headers.append(r)
            segments.append([])
        elif "error" in r:
            errors += 1
        else:
            segments[-1].append(r)
    return headers, [s for s in segments if s], errors


# A disk that appears after the first sample counts its whole counter only if it is small (1 GiB in 512-byte sectors).
APPEARED_LATER_MAX_SECTORS = 2_097_152


# At most the gap threshold (900 s). With a huge `every` a gap of days would cost a single expected sample.
MAX_EVERY = 900


def _valid_every(every) -> bool:
    return isinstance(every, (int, float)) and not isinstance(every, bool) and math.isfinite(every) and every > 0


def _why_no_coverage(rows: list[dict]) -> str | None:
    """Why the coverage cannot be computed, or None. The rows must move forward in time: with the runs in reverse order
    the gap between one run and the next would not be seen. Every header, even of a run without rows, must have an
    `every` that is numeric, greater than zero and at most MAX_EVERY."""
    before = None
    for i, r in enumerate(rows):
        t = r.get("t")
        if before is not None and t < before:
            return (f"row {i + 1}: t={t:g} comes before the previous row (t={before:g}); the rows must be in "
                    "time order, runs included")
        before = t
        if i == 0 and r.get("type") != "header":
            # samples before any header (file made by hand or truncated at the top)
            return "row 1: samples before a header: the `every` of their run is missing"
        if r.get("type") == "header":
            # every header, even of a run without rows, because its `every` counts for the gap until the next one
            every = r.get("every")
            if not _valid_every(every):
                return (f"row {i + 1}: its run has no numeric `every` greater than zero in the header "
                        f"({every!r})")
            if every > MAX_EVERY:
                return f"row {i + 1}: its run has `every` {every:g} s, above the maximum of {MAX_EVERY} s"
    return None


def _coverage(rows: list[dict]) -> tuple[int, int | None]:
    """(good samples, expected samples). For each run of the script, even one without a single good sample, the
    expected samples are the duration (from the header to the last row, errors included) divided by `every` (written
    in the header). Error rows and gaps lower the coverage; the time span alone does not.
    The time between one run and the next (script stopped, computer off) counts as time without samples: a run that
    is not the last lasts until the header of the next one, with its own `every`. So the coverage is over the calendar
    of the whole file, from the first row to the last.
    If a run with rows has no numeric `every` (file from an old version, or made by hand) the expected samples are
    `None`: they are not guessed from the median of the intervals. The same if the rows do not move forward in time or
    if an `every` exceeds MAX_EVERY: the reason is in `coverage_reason` of the summary (`_why_no_coverage`)."""
    if _why_no_coverage(rows):
        return sum(1 for r in rows if r.get("type") != "header" and "error" not in r), None
    blocks: list[dict] = [{"start": None, "every": None, "end": None, "good": 0, "rows": 0}]
    for r in rows:
        if r.get("type") == "header":
            blocks[-1]["next"] = r["t"]
            blocks.append({"start": r["t"], "every": r.get("every"), "end": r["t"], "good": 0, "rows": 0})
            continue
        b = blocks[-1]
        if b["start"] is None or b["rows"] == 0:
            b["start"] = r["t"]  # counted from the first row: the header reads delay the first sample
        b["rows"] += 1
        b["end"] = r["t"]
        if "error" not in r:
            b["good"] += 1
    good = expected = 0
    for b in blocks:
        if b["start"] is None:
            continue
        if not _valid_every(b["every"]):
            return sum(x["good"] for x in blocks), None
        good += b["good"]
        # the margin covers the rounding error of the seconds (59.9999... / 60)
        n = int((b["end"] - b["start"]) / b["every"] + 1e-6) + 1
        if b.get("next") is not None and b["next"] > b["end"]:
            # the grid points in [start, header of the next run); an immediate restart of the script does not cost
            # extra expected samples
            n = max(n, math.ceil((b["next"] - b["start"]) / b["every"] - 1e-6))
        expected += max(b["good"], n)
    return good, expected


def _sectors_restarted(prev: dict, c: dict) -> bool:
    """The sectors written went down on a disk that was there in both samples. A disk that disappears (SD card
    removed) or a truncated output are not a reboot. Without the per-disk detail (older files) the sum is used."""
    a, b = prev.get("sectors_per_disk"), c.get("sectors_per_disk")
    if isinstance(a, dict) and isinstance(b, dict):
        return any(b[d] < a[d] for d in a.keys() & b.keys())
    return (prev.get("sectors_written") is not None and c.get("sectors_written") is not None
            and c["sectors_written"] < prev["sectors_written"])


def _note_appeared(registry: dict[str, dict], name: str, key: str, sectors: int) -> None:
    entry = registry.setdefault(name, {"counted_bytes": 0, "ignored_bytes": 0})
    entry[key] += sectors * SECTOR


def _validate_rows(rows: list[dict]) -> None:
    """Rows missing `t` (or the uptime, in samples) are a damaged file: ValueError with the row, never a KeyError."""
    def number(x) -> bool:
        return isinstance(x, (int, float)) and not isinstance(x, bool) and math.isfinite(x)

    for i, r in enumerate(rows, 1):
        if not number(r.get("t")):
            raise ValueError(f"row {i}: `t` missing or not a number")
        if r.get("type") != "header" and "error" not in r:
            if not number(r.get("uptime_s")):
                raise ValueError(f"row {i}: the sample has no numeric `uptime_s`")
            _validate_sample(i, r, number)


def _validate_sample(i: int, r: dict, number) -> None:
    """The sources of a sample have the shape that `summarize` reads: files edited by hand give a clear error with the
    row number, not a traceback."""
    def no(what: str):
        raise ValueError(f"row {i}: {what}")

    def obj(name: str, fields: tuple[str, ...]) -> dict | None:
        v = r.get(name)
        if v is None:
            return None
        if not isinstance(v, dict) or not all(number(v.get(k)) for k in fields):
            no(f"`{name}` does not have numeric {', '.join(fields)}")
        return v

    obj("ram", ("total_kb", "available_kb"))
    obj("process", ("pid", "rss_kb"))
    b = obj("battery", ("level", "temperature_dc"))
    if b is not None and not isinstance(b.get("plugged"), bool):
        no("`battery` does not have `plugged` true or false")
    if b is not None and b.get("charge_uah") is not None and not number(b["charge_uah"]):
        no("`battery` has a `charge_uah` that is not a number")
    if r.get("errors") is not None and not isinstance(r["errors"], dict):
        no("`errors` is not a map source -> message")
    if r.get("sectors_written") is not None and not number(r["sectors_written"]):
        no("`sectors_written` is not a number")
    disks = r.get("sectors_per_disk")
    if disks is not None and (not isinstance(disks, dict) or not all(number(v) for v in disks.values())):
        no("`sectors_per_disk` is not a map disk -> number")
    net = r.get("network")
    if net is not None and (not isinstance(net, dict) or not all(
            isinstance(v, dict) and number(v.get("rx")) and number(v.get("tx")) for v in net.values())):
        no("`network` is not a map interface -> numeric rx and tx")


def summarize(rows: list[dict], max_gap_s: float | None = None) -> dict:
    _validate_rows(rows)
    headers, segments, n_errors = _segments(rows)
    samples = [c for s in segments for c in s]
    if len(samples) < 2:
        raise ValueError("at least two samples are needed")
    if max_gap_s is None:
        # the gap is measured on `every` (from the header), not on the median of the intervals: with two distant
        # samples the median is the interval itself and no gap would be a gap
        every = [h["every"] for h in headers if _valid_every(h.get("every"))]
        intervals = every or [b["t"] - a["t"] for s in segments for a, b in pairwise(s)]
        max_gap_s = max(3 * statistics.median(intervals), 900) if intervals else 900
    good, expected = _coverage(rows)
    days = sum(s[-1]["t"] - s[0]["t"] for s in segments) / 86400
    sectors = 0
    rx_if: dict[str, int] = {}
    tx_if: dict[str, int] = {}
    reboots = inferred_from_time = resets = killed = without_process = ps_read = ps_alive = 0
    discard = {"charging": 0, "level_rising": 0, "gap": 0, "reboot": 0, "no_data": 0}
    discharge_pct = discharge_hours = discharge_uah = hours_plugged = hours_without_data = 0.0
    charge_valid = 0
    unread_sources: dict[str, int] = {}
    # the disks that appeared after the first sample, with the outcome of the threshold and the bytes of their first value
    appeared_later: dict[str, dict] = {}
    # the source of the writes of each run (disks or pgpgout), chosen by the first sample that reads them
    write_sources: list[str | None] = []
    source_changed = 0
    for s in segments:
        last: dict[str, int] = {}
        base: set[str] = set()  # groups of counters (sectors, network) that already have a starting point
        pending: dict[str, bool] = {}
        last_pid = None
        prev = None
        run_source = None
        for c in s:
            for k in (c.get("errors") or {}):  # `errors: null` passes validation
                unread_sources[k] = unread_sources.get(k, 0) + 1
            source_c = source_of_writes(c.get("sectors_per_disk"))
            run_source = run_source or source_c
            if source_c is not None and source_c != run_source:
                # A change of source within the same run (files written by older versions) is an error of the writes
                # of that sample: `pgpgout` and the disks count different things and their deltas do not add up.
                c = {**c, "sectors_per_disk": None, "sectors_written": None}
                source_changed += 1
                unread_sources["writes"] = unread_sources.get("writes", 0) + 1
            reb = False
            if prev is not None:
                boot_a, boot_b = prev["t"] - prev["uptime_s"], c["t"] - c["uptime_s"]
                # A reboot: the uptime went down, or the boot time shifted AND the phone has been on for less time
                # than what passed between the two samples. Without the second condition a forward jump of the
                # computer clock (NTP, resume from suspend) would be read as a reboot.
                dt_clock = c["t"] - prev["t"]
                dropped = c["uptime_s"] < prev["uptime_s"]
                from_time = boot_b - boot_a > BOOT_TOLERANCE_S and c["uptime_s"] < dt_clock + BOOT_TOLERANCE_S
                # A reboot that the clock does not show (boot time moved by less than the tolerance) is shown by the
                # sectors-written counter, which restarts from zero.
                from_sectors = _sectors_restarted(prev, c)
                reb = dropped or from_time or from_sectors
                reboots += reb
                inferred_from_time += reb and not dropped
                if reb:
                    last_pid = None
                if c["t"] - prev["t"] > max_gap_s:
                    hours_without_data += (c["t"] - prev["t"]) / 3600
            pending = {k: p or reb for k, p in pending.items()}
            values = {}
            if isinstance(c.get("sectors_per_disk"), dict):
                for name, v in c["sectors_per_disk"].items():
                    values[f"s:{name}"] = v
            elif c.get("sectors_written") is not None:
                values["sectors"] = c["sectors_written"]
            for name, v in (c.get("network") or {}).items():
                values[f"rx:{name}"] = v["rx"]
                values[f"tx:{name}"] = v["tx"]
            new_groups = set()
            for k, v in values.items():
                group = "sectors" if k == "sectors" or k.startswith("s:") else "network"
                if k in last:
                    d, rst = _delta(last[k], v, pending.get(k, False))
                elif group in base and (group != "sectors" or v <= APPEARED_LATER_MAX_SECTORS):
                    # interface or disk born after the starting point: the counter starts from 0. A disk with an
                    # already large counter was not born now: the first sample had a truncated output.
                    d, rst = v, False
                    if k.startswith("s:"):
                        _note_appeared(appeared_later, k[2:], "counted_bytes", v)
                else:
                    d, rst = 0, False  # first value read: only the starting point
                    if k.startswith("s:") and group in base:
                        _note_appeared(appeared_later, k[2:], "ignored_bytes", v)  # above the threshold
                new_groups.add(group)
                resets += rst
                if group == "sectors":
                    sectors += d
                elif k.startswith("rx:"):
                    rx_if[k[3:]] = rx_if.get(k[3:], 0) + d
                else:
                    tx_if[k[3:]] = tx_if.get(k[3:], 0) + d
                last[k] = v
                pending[k] = False
            base |= new_groups
            # node process: remember the last pid seen even if it disappeared in between
            if c.get("ps_read", True):
                ps_read += 1
                if c.get("process"):
                    ps_alive += 1
                    if last_pid is not None and c["process"]["pid"] != last_pid:
                        killed += 1
                    last_pid = c["process"]["pid"]
                else:
                    without_process += 1
            # battery: only unplugged pairs, without reboot, level not rising, without long gaps
            if prev is not None:
                ba, bb = prev.get("battery"), c.get("battery")
                dt = c["t"] - prev["t"]
                if ba is None or bb is None:
                    discard["no_data"] += 1
                elif ba["plugged"] or bb["plugged"]:
                    discard["charging"] += 1
                    hours_plugged += dt / 3600
                elif reb:
                    discard["reboot"] += 1
                elif dt > max_gap_s:
                    discard["gap"] += 1
                elif bb["level"] > ba["level"]:
                    discard["level_rising"] += 1
                else:
                    discharge_pct += ba["level"] - bb["level"]
                    discharge_hours += dt / 3600
                    if ba.get("charge_uah") is not None and bb.get("charge_uah") is not None \
                            and bb["charge_uah"] <= ba["charge_uah"]:
                        discharge_uah += ba["charge_uah"] - bb["charge_uah"]
                        charge_valid += 1
            prev = c
        write_sources.append(run_source)
    # the time between one run and the next, too, if longer than a gap, is time without data
    for a, b in pairwise(segments):
        if b[0]["t"] - a[-1]["t"] > max_gap_s:
            hours_without_data += (b[0]["t"] - a[-1]["t"]) / 3600
    rss =[c["process"]["rss_kb"] for c in samples if c.get("process")]
    avail = [c["ram"]["available_kb"] for c in samples if c.get("ram")]
    totals = [c["ram"]["total_kb"] for c in samples if c.get("ram")]
    temperatures = [c["battery"]["temperature_dc"] for c in samples if c.get("battery")]
    per_day = (lambda x: round(x / days, 1)) if days > 0 else (lambda _x: None)
    writes_note = ("sectors written at the block layer, by the whole phone: this is not flash wear "
                   "(TRIM, wear leveling and write amplification sit below)")
    writes_read = any(c.get("sectors_written") is not None for c in samples)
    from_vmstat = write_sources.count(VMSTAT_PGPGOUT)
    if from_vmstat:
        writes_note += (f"; in {from_vmstat} runs out of {len(segments)} the source is /proc/vmstat (pgpgout), because in "
                        f"the first sample of those runs /proc/diskstats and /sys/block could not be read. {PGPGOUT_NOTE}")
    if source_changed:
        writes_note += (f"; {source_changed} samples with the writes from a source different from that of their run "
                        "are not counted (they are among the unread sources)")
    rx, tx = sum(rx_if.values()), sum(tx_if.values())
    uptime_coverage = round(ps_read / expected, 3) if expected else None
    return {
        "samples": len(samples), "days": round(days, 3), "script_runs": len(segments),
        "error_rows": n_errors,
        "coverage": round(good / expected, 3) if expected else None,
        "expected_samples": expected,
        # why `coverage` is null (rows out of order, `every` missing, not positive or above MAX_EVERY)
        "coverage_reason": _why_no_coverage(rows),
        "hours_without_data": round(hours_without_data, 2),
        # a single header: the object; several runs: the list of all of them, so that each one can be checked
        "header": (headers if len(headers) > 1 else headers[0]) if headers else None,
        # the same two values as inside `node` and `battery`, also at the top
        "node_uptime_pct": round(100 * ps_alive / ps_read, 1) if ps_read else None,
        # the uptime has as denominator the samples in which `ps` was read, so its coverage is that, over the same
        # expected samples as `coverage`; good samples with `ps_read` false do not count
        "uptime_coverage": uptime_coverage,
        "hours_unplugged": round(discharge_hours, 2),
        "phones": sorted({str(h.get("serial_hash")) for h in headers}),
        "unread_sources": unread_sources,
        "ram": {"total_kb": totals[0] if totals else None,
                "min_available_kb": min(avail) if avail else None,
                "process_rss_avg_kb": round(sum(rss) / len(rss)) if rss else None,
                "process_rss_max_kb": max(rss) if rss else None},
        "node": {"node_uptime_pct": round(100 * ps_alive / ps_read, 1) if ps_read else None,
                 "samples_with_process": ps_alive, "samples_ps_read": ps_read,
                 "uptime_coverage": uptime_coverage},
        "flash_writes": {"total_bytes": sectors * SECTOR if writes_read else None,
                         "mb_per_day": per_day(sectors * SECTOR / 1e6) if writes_read else None,
                         "whole_phone": True, "note": writes_note,
                         "source_per_run": write_sources, "samples_source_changed": source_changed,
                         "disks_appeared_later": appeared_later,
                         "note_disks_appeared_later": (
                             "disks that were not there in the first sample: below the threshold of "
                             f"{APPEARED_LATER_MAX_SECTORS * SECTOR} bytes their counter is counted in full (counted_bytes), "
                             "above it is ignored (ignored_bytes) because it could be a truncated output")},
        "traffic": {"rx_bytes": rx, "tx_bytes": tx, "mb_per_day": per_day((rx + tx) / 1e6),
                    "per_interface": {n: {"rx": rx_if.get(n, 0), "tx": tx_if.get(n, 0)} for n in sorted({*rx_if, *tx_if})},
                    "whole_phone": True,
                    "note": "sum of all physical interfaces: rmnet_ipa0 and rmnet_data0 might count twice"},
        "battery": {"discharge_pct_total_unplugged": discharge_pct,
                    "pct_per_hour_unplugged": round(discharge_pct / discharge_hours, 2) if discharge_hours else None,
                    "hours_unplugged": round(discharge_hours, 2), "hours_plugged": round(hours_plugged, 2),
                    "discharge_uah_unplugged": discharge_uah if charge_valid else None,
                    "discarded_pairs": discard,
                    "max_temperature_c": max(temperatures) / 10 if temperatures else None,
                    "warning": "with adb over a USB cable the phone is powered: adb over Wi-Fi is needed"},
        "events": {"phone_reboots": reboots, "reboots_without_uptime_drop": inferred_from_time, "counters_reset": resets, "process_killed": killed,
                   "samples_without_process": without_process},
    }


# ---------------------------------------------------------------- check before the measurement

MIN_SDK = 28  # Android 9: the minSdk of Pocket Node
REQUIRED_ABI = "arm64-v8a"


def check(adb: Adb, process: str = "libbitcoind") -> tuple[bool, list[str]]:
    """The one-minute test: (all ready?, lines to show). Raises AdbError if the phone does not answer."""
    lines: list[str] = []
    ready = True

    def prop(name: str) -> str:
        try:
            return adb.shell("getprop", name).strip()
        except AdbError as e:
            if e.connection:
                raise
            return ""

    sdk, version, abi = prop("ro.build.version.sdk"), prop("ro.build.version.release"), prop("ro.product.cpu.abilist")
    model = " ".join(x for x in (prop("ro.product.manufacturer"), prop("ro.product.model")) if x) or "unknown"
    lines.append(f"phone: {model}, Android {version or '?'} (SDK {sdk or '?'}), ABI {abi or '?'}")
    if not sdk.isdigit():
        ready = False
        lines.append("NO   Android version unreadable (getprop ro.build.version.sdk)")
    elif int(sdk) < MIN_SDK:
        ready = False
        lines.append(f"NO   Android too old: Android 9 (SDK {MIN_SDK}) or newer is needed")
    else:
        lines.append("OK   Android 9 or newer")
    if REQUIRED_ABI in [x.strip() for x in abi.split(",")]:
        lines.append("OK   ARM64 processor (arm64-v8a)")
    else:
        ready = False
        lines.append("NO   the processor is not ARM64 (arm64-v8a missing): Pocket Node does not install")
    c = sample(adb, process)
    errors = c.get("errors", {})
    for source, name in (("ram", "RAM"), ("writes", "flash writes"), ("network", "traffic"), ("battery", "battery"),
                         ("process", "process list")):
        if source in errors:
            ready = False
            lines.append(f"NO   {name}: cannot be read from adb ({errors[source]})")
        else:
            lines.append(f"OK   {name}: readable")
    if source_of_writes(c["sectors_per_disk"]) == VMSTAT_PGPGOUT:
        lines.append("NOTE flash writes: /proc/diskstats and /sys/block cannot be read, the source is pgpgout from "
                     f"/proc/vmstat: {PGPGOUT_NOTE}. Write it in the notes of the measurement")
    if c["ps_read"] and c["process"] is None:
        ready = False
        lines.append(f"NO   the node is not running: no process \"{process}...\". Open Pocket Node and start the node")
    elif c["process"]:
        lines.append(f"OK   node running: pid {c['process']['pid']}, {c['process']['rss_kb'] // 1024} MB of RAM")
    if c["battery"] and c["battery"]["plugged"]:
        lines.append("NOTE the phone is powered (cable or charger): fine for this test, but the 7-day measurement "
                     "is done with adb over Wi-Fi and the phone unplugged, otherwise the battery is not measured")
    lines.append("READY to measure" if ready else "NOT READY: fix the NO lines and run again")
    return ready, lines


# ---------------------------------------------------------------- command line

def record(adb: Adb, out: Path, every: float, days: float, process: str, now=time.time, sleep=time.sleep,
           serial: str | None = None) -> int:
    """Writes the header and then one sample every `every` seconds for `days` days. If adb disappears, it retries and
    records the gap. Any read error becomes an `error` line, never the end of the measurement.

    The source of the writes (the disks or `pgpgout`) is fixed at the first sample that reads them and stays the same
    for the whole run: if in a sample that source fails, the writes are `null`, not those of another source.
    To fix `pgpgout`, `DISK_RETRIES` samples in a row in which the disks cannot be read are needed; the first ones,
    which would have fixed the source on a transient empty output, have `null` writes.

    The samples sit on a fixed grid (the time of the header plus a multiple of `every`): the time taken by the reads
    does not lengthen the period, and a late sample skips the lost grid points, which count as missing."""
    end = now() + days * 86400
    written = 0
    with out.open("a", encoding="utf-8") as f:
        head = header(adb, now, serial, every)
        f.write(json.dumps(head) + "\n")
        writes_source = None  # fixed by the first sample that reads the writes, for the whole run
        on_pgpgout = 0  # samples in a row in which the disks could not be read and the writes came from pgpgout
        while now() < end:
            try:
                row = sample(adb, process, now, writes_source)
                if writes_source is None and source_of_writes(row.get("sectors_per_disk")) == VMSTAT_PGPGOUT:
                    on_pgpgout += 1
                    if on_pgpgout < DISK_RETRIES:
                        # a transient empty output of diskstats and /sys/block must not fix pgpgout for the whole
                        # run. This sample does not count for the writes and the disks are tried again at the next.
                        row = {**row, "sectors_written": None, "sectors_per_disk": None,
                               "errors": {**(row.get("errors") or {}),
                                          "writes": f"disks not read, retrying (sample {on_pgpgout} of "
                                                    f"{DISK_RETRIES - 1} before falling back to pgpgout)"}}
                else:
                    on_pgpgout = 0
                writes_source = writes_source or source_of_writes(row.get("sectors_per_disk"))
            except (AdbError, *READ_ERRORS) as e:
                row = {"t": now(), "error": str(e)}
            f.write(json.dumps(row) + "\n")
            f.flush()
            written += "error" not in row
            current = now()
            sleep(head["t"] + (math.floor((current - head["t"]) / every) + 1) * every - current)
    return written


def read_rows(text: str) -> list[dict]:
    """The JSON rows of the file. A truncated last row (computer turned off while writing) is dropped with a warning;
    an unreadable row in the middle is a damaged file and gives ValueError."""
    pieces = [x for x in text.splitlines() if x.strip()]
    rows = []
    for i, x in enumerate(pieces):
        try:
            r = json.loads(x)
        except json.JSONDecodeError as e:
            if i == len(pieces) - 1:
                print("warning: the last row is truncated and does not count", file=sys.stderr)
                break
            raise ValueError(f"row {i + 1} unreadable ({e.msg})") from e
        if not isinstance(r, dict):
            raise ValueError(f"row {i + 1}: not a JSON object")  # noqa: TRY004
        rows.append(r)
    return rows


def _positive(text: str) -> float:
    try:
        v = float(text)
    except ValueError:
        raise argparse.ArgumentTypeError(f"'{text}' is not a number") from None
    if not math.isfinite(v) or v <= 0:
        raise argparse.ArgumentTypeError(f"'{text}' must be a number greater than zero")
    return v


def _every(text: str) -> float:
    v = _positive(text)
    if v > MAX_EVERY:
        raise argparse.ArgumentTypeError(f"'{text}' is above {MAX_EVERY} seconds: the coverage would not be valid")
    return v


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("record")
    r.add_argument("--out", type=Path, required=True)
    r.add_argument("--serial")
    r.add_argument("--adb", default="adb", help="adb command (default: adb)")
    r.add_argument("--every", type=_every, default=300, help=f"seconds between samples, at most {MAX_EVERY} (default: 300)")
    r.add_argument("--days", type=_positive, default=7)
    r.add_argument("--process", default="libbitcoind")
    k = sub.add_parser("check")
    k.add_argument("--serial")
    k.add_argument("--adb", default="adb", help="adb command (default: adb)")
    k.add_argument("--process", default="libbitcoind")
    s = sub.add_parser("summarize")
    s.add_argument("data", type=Path)
    a = p.parse_args(argv)
    if a.cmd == "check":
        try:
            ready, lines = check(Adb(a.adb.split(), a.serial), a.process)
        except AdbError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        print("\n".join(lines))
        return 0 if ready else 1
    if a.cmd == "record":
        adb = Adb(a.adb.split(), a.serial)
        start = time.monotonic()
        try:
            trial = sample(adb, a.process)  # test right away: better to stop now than after 7 days of errors
        except AdbError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        duration = time.monotonic() - start
        if duration > a.every / 2:
            print(f"warning: a sample takes {duration:.0f} s and --every is {a.every:g} s: late samples skip "
                  "grid points and the coverage drops; increase --every.", file=sys.stderr)
        for source, reason in trial.get("errors", {}).items():
            print(f"warning: the source '{source}' cannot be read from this phone: {reason}", file=sys.stderr)
        print(f"{record(adb, a.out, a.every, a.days, a.process, serial=a.serial)} samples written to {a.out}")
        return 0
    try:
        rows = read_rows(a.data.read_text(encoding="utf-8"))
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    try:
        summary = summarize(rows)
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    print(json.dumps(summary, indent=1, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
