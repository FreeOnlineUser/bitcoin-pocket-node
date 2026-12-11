#!/usr/bin/env python3
"""A fake adb for the tests: it answers like a phone, reading its state from a JSON file.

The path of the file is in the environment variable FAKE_ADB_STATE; the tests rewrite it between one sample and the
next to simulate the passing of time, a reboot (counters and uptime restart) or a killed process (new pid).
It imitates the format of /proc/meminfo, /proc/diskstats, /sys/block/*/stat, /proc/net/dev, toybox `ps`, `getprop` and
`dumpsys battery` as seen from `adb shell`. It can also produce the cases that are feared on real phones:
- `denied`: commands (exact text) that answer "Permission denied" with exit 1 (the adb shell may be unable to read
  /proc/diskstats: SELinux);
- `empty`: commands with exit 0 and no text (adb dropping halfway); `truncated`: commands that give only the first line;
- `usb`: phone powered by the cable (`USB powered: true`), like every phone measured with adb over USB;
- `interfaces`: counters per interface (also more than one, also `rmnet_ipa0` and `rmnet_data0`); `disks`: several disks;
- `extra_processes`: `ps` lines before the node (e.g. a `logcat -s libbitcoind` that contains the name);
- `pgpgout_kb`: if present, `cat /proc/vmstat` answers with that `pgpgout` (otherwise it is an unexpected command);
- `props`: values of `getprop`; `battery_status`, `voltage_mv`, `charge_uah`.
It is not a phone: the match with a real phone must be confirmed at the first real measurement.
"""

import json
import os
import subprocess
import sys


def main() -> int:
    argv = sys.argv[1:]
    if argv[:1] == ["-s"]:
        argv = argv[2:]
    s = json.load(open(os.environ["FAKE_ADB_STATE"], encoding="utf-8"))  # noqa: SIM115
    if s.get("mode") == "no_phone":
        print("adb: no devices/emulators found", file=sys.stderr)
        return 1
    if s.get("mode") == "offline":
        print("error: device offline", file=sys.stderr)
        return 1
    if argv[:1] != ["shell"]:
        print("fake adb: only `shell`", file=sys.stderr)
        return 2
    cmd = " ".join(argv[1:])  # as adb does: the arguments are joined with a space, without quotes
    # Like the phone shell, which must parse the command before running it: a real `sh -n`. A command that is not
    # syntactically valid gives an error and no answer, even if "we would recognise it" from its prefix.
    syntax = subprocess.run(["sh", "-n", "-c", cmd], capture_output=True, text=True, check=False)
    if syntax.returncode != 0:
        # One line, as the phone prints it: bash (macOS sh) spreads its message over two
        print(f"/system/bin/sh: syntax error: {' '.join(syntax.stderr.split())}", file=sys.stderr)
        return 2
    if cmd in s.get("denied", []):
        print(f"{cmd.split()[-1]}: Permission denied", file=sys.stderr)
        return 1
    if cmd in s.get("empty", []):
        return 0
    text = answer(s, cmd)
    if text is None:
        print(f"fake adb: unexpected command: {cmd}", file=sys.stderr)
        return 3
    if cmd in s.get("truncated", []):
        text = text.splitlines()[0] + "\n" if text.strip() else ""
    print(text, end="")
    return 0


def answer(s: dict, cmd: str) -> str | None:
    if cmd == "cat /proc/uptime":
        return f"{s['uptime']:.2f} {s['uptime'] * 3:.2f}\n"
    if cmd == "cat /proc/meminfo":
        return (f"MemTotal:       {s['ram_total_kb']} kB\nMemFree:         100000 kB\n"
                f"MemAvailable:   {s['ram_available_kb']} kB\n")
    disks = s.get("disks") or [["sda", s["sectors"]]]
    if cmd == "cat /proc/diskstats":
        # the whole disks, plus a partition (not to be counted twice) and a loop device (to be ignored)
        lines = []
        for i, (name, sectors) in enumerate(disks):
            lines.append(f"   8       {i * 16} {name} 100 0 2000 50 300 0 {sectors} 70 0 10 120")
            lines.append(f"   8       {i * 16 + 1} {name}1 90 0 1800 40 {sectors // 2} 0 {sectors // 2} 60 0 9 100")
        lines.append("   7       0 loop0 5 0 40 1 0 0 0 0 0 1 1")
        return "\n".join(lines) + "\n"
    if cmd.startswith("for f in /sys/block/"):
        lines = []
        for name, sectors in disks:
            lines.append(f"/sys/block/{name}/stat")
            lines.append(f"     100        0     2000       50      300        0 {sectors:>8}       70        0       10      120")
        lines += ["/sys/block/loop0/stat", "       5        0       40        1        0        0        0        0        0        1        1"]
        return "\n".join(lines) + "\n"
    if cmd == "cat /proc/vmstat" and s.get("pgpgout_kb") is not None:
        # only if the state asks for it: like the Android 11 emulator, where diskstats and /sys/block are denied
        return f"nr_free_pages 12345\npgpgin 99999\npgpgout {s['pgpgout_kb']}\npswpout 0\n"
    if cmd == "cat /proc/net/dev":
        interfaces = s.get("interfaces") or {"wlan0": {"rx": s["rx"], "tx": s["tx"]}}
        lines = ["Inter-|   Receive                                                |  Transmit",
                 " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed",
                 "    lo: 999999 10 0 0 0 0 0 0 999999 10 0 0 0 0 0 0"]
        lines += [f" {n}: {v['rx']} 1000 0 0 0 0 0 0 {v['tx']} 900 0 0 0 0 0 0" for n, v in interfaces.items()]
        return "\n".join(lines) + "\n"
    if cmd == "ps -A -o PID,RSS,ARGS":
        lines = ["  PID   RSS ARGS", "    1  2000 init", *s.get("extra_processes", [])]
        if s.get("process"):
            lines.append(f" {s['process']['pid']} {s['process']['rss_kb']} /data/app/lib/arm64/libbitcoind.so -datadir=/x")
        return "\n".join(lines) + "\n"
    if cmd == "dumpsys battery":
        ac = "true" if s["plugged"] and not s.get("usb") else "false"
        usb = "true" if s.get("usb") else "false"
        extra = ""
        if s.get("voltage_mv") is not None:
            extra += f"  voltage: {s['voltage_mv']}\n"
        if s.get("charge_uah") is not None:
            extra += f"  Charge counter: {s['charge_uah']}\n"
        return (f"Current Battery Service state:\n  AC powered: {ac}\n  USB powered: {usb}\n  Wireless powered: false\n"
                f"  status: {s.get('battery_status', 3)}\n  level: {s['level']}\n  scale: 100\n{extra}"
                f"  temperature: {s['temperature_dc']}\n")
    if cmd.startswith("getprop "):
        return f"{s.get('props', {}).get(cmd.split()[1], '')}\n"
    return None


if __name__ == "__main__":
    sys.exit(main())
