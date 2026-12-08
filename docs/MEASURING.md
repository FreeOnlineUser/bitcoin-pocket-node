# Measuring a node on a phone

For anyone with an Android phone and a computer: ten minutes to find out whether the measurement works on their
phone, then seven days to find out whether the node stays up and what it costs in battery, flash writes and traffic.

The script is [tools/measure.py](../tools/measure.py). It does not change anything on the phone: it reads, via adb,
the same numbers you can see from the developer settings. It needs no root and no unlocked bootloader.

## 0. What you need

- **The phone**: Android 9 or newer, ARM64 processor (almost every phone from 2017 onwards). No particular model. An
  old phone is fine, and in fact useful: measurements on old phones are as interesting as on new ones.
- **Space**: at least 25 GB free on the phone (the node takes about 13 GB once synced, and at the start it downloads
  a snapshot of about 9 GB).
- **Network**: a home Wi-Fi without traffic caps. At the start the node downloads about ten GB.
- **A computer** (Linux, macOS or Windows) with Python 3.10 or newer and Google's
  [Android platform-tools](https://developer.android.com/tools/releases/platform-tools) (they contain `adb`),
  switched on and on the same Wi-Fi network as the phone for all seven days, without going to sleep.
- **No funds on the phone.** This measurement does not need the Lightning wallet; keep no funds on a test phone.
- The `tools/` folder of this repository (`measure.py` is the only file needed to measure).

A person's time: one hour on the first day (mostly waiting), five minutes a day to check, half an hour at the end.

## 1. Is the phone suitable?

On the phone: **Settings → About phone → Android version**: it must be 9 or higher. The processor is checked by the
script at step 4 (line "ARM64 processor"). If Android is 8 or lower, the phone is not supported: stop here.

## 2. USB debugging

1. **Settings → About phone**, tap **Build number** seven times (on some phones it is inside "Software
   information"). "You are now a developer" appears.
2. **Settings → System → Developer options** (the path changes a little from brand to brand: search for "developer"
   in the settings) and turn on **USB debugging**.
3. Connect the phone to the computer with the cable. On the phone "Allow USB debugging?" appears: confirm.
4. On the computer, in a terminal: `adb devices`. A line ending in `device` must appear. If it says
   `unauthorized`, look at the phone screen and confirm.

## 3. Installing Pocket Node

1. Download the latest release APK from the
   [releases page](https://github.com/FreeOnlineUser/bitcoin-pocket-node/releases) (at the time of writing,
   v0.39.2-alpha).
2. Check its hash: `sha256sum bitcoin-pocket-node-<version>.apk` (on macOS `shasum -a 256 …`, on Windows
   `certutil -hashfile … SHA256`) must give the SHA-256 that GitHub shows next to that file on the release page. It
   protects against a damaged download, not against a wrong APK published by the author.
3. Install: `adb install bitcoin-pocket-node-<version>.apk`.
4. Open the app on the phone. Choose the snapshot source: if you have no other node at home, **"Download
   snapshot"** (AssumeUTXO, 3-6 hours according to the README). The snapshot is checked against the hash compiled
   into Bitcoin Core before it is used.
5. Give the app the permissions it asks for (notifications). Then **Settings → Apps → Pocket Node → Battery →
   Unrestricted** (the name changes: "Don't optimize", "No restrictions"). Write down whether you did it: it is one
   of the things the measurement must tell.
6. Wait until the node is synced (the main screen says so). The test of step 4 can be done earlier too, but the
   seven-day measurement starts afterwards.

## 4. The ten-minute test (with the cable)

From the `tools/` folder:

```bash
python3 measure.py check
```

It says, line by line, whether the phone meets the criterion (Android 9+, ARM64), whether the five reads work without
root (RAM, flash writes, traffic, battery, process list) and whether the node is running. It ends with
`READY to measure` or `NOT READY`. A `NOTE` line about the cable is normal at this step. A `NOTE` line about the
writes says that the disk counters are denied and that the writes will come from `pgpgout` (see "What this
measurement does not tell" at the end): the measurement can be done anyway, but write it in the notes.

If it is ready, ten minutes of measurement, one sample every 30 seconds:

```bash
python3 measure.py record --out ten-minutes.jsonl --every 30 --days 0.007
python3 measure.py summarize ten-minutes.jsonl > ten-minutes-summary.json
```

In the summary look at: `coverage` close to 1, `unread_sources` empty (`{}`), `node_uptime_pct` 100. If a source
cannot be read, the seven-day measurement can be done anyway, but that source will be missing: write it down (see
step 7).

**If it is not ready:** the `NO` line says why. "the node is not running": open Pocket Node and start the node.
"cannot be read": the phone maker forbids that read to the adb shell; send the `ten-minutes.jsonl` file anyway, it
is useful information.

## 5. Switching to adb over Wi-Fi

With the cable the phone is always powered and the battery cannot be measured. For seven days adb over Wi-Fi is used.

- **Android 11 or newer:** in Developer options turn on **Wireless debugging**, tap it, then **Pair device with
  pairing code**. On the computer: `adb pair IP:PORT` (those of the pairing window) and the code. Then
  `adb connect IP:PORT` with the address and port shown on the "Wireless debugging" page (they are different from
  the pairing ones).
- **Android 9 or 10:** with the cable still connected, `adb tcpip 5555`; find the phone IP (Settings → Wi-Fi → the
  network → Advanced); unplug the cable; `adb connect IP:5555`.

Check with `adb devices`: `IP:PORT device` must appear. Then, with the phone **unplugged from the cable**:

```bash
python3 measure.py check --serial IP:PORT
```

It must say `READY to measure`, without the `NOTE` line about the cable.

## 6. The seven days

```bash
python3 measure.py record --out seven-days.jsonl --serial IP:PORT --every 300 --days 7.2
```

One sample every five minutes for 7.2 days (the margin is needed: the summary must count at least 7 full days).
The margin is enough for a continuous run; if the script stops and you restart it, the days in the summary are the
sum of the measured stretches, without the gaps between one stretch and the next, and can stay below 7: that is
why they are checked at step 7. Leave the terminal open and the computer on, with sleep disabled.

The phone, in those days:

- **stays on charge the way a real node stays at home**, except for **a window of at least eight hours off the
  charger** (one night is fine), to measure the battery. Write down when.
- Is used as it would be used: if it is an everyday phone, it is used; if it is a phone in a drawer, it stays in the
  drawer.
- **Do not close Pocket Node by hand.** If Android closes it by itself, that is exactly what is being measured.

Every day, a one-minute check, from a second terminal: `python3 measure.py summarize seven-days.jsonl` and look at
`coverage` and `node_uptime_pct`. If the phone rebooted or the Wi-Fi changed, adb over Wi-Fi turns off (on Android
11+ the port changes too): run `adb connect` again (step 5). The script records the gap and carries on by itself as
soon as the phone answers again. If the script stopped (computer off), restart it with the same `--out` and the same
`--serial`: the file grows and the two stretches stay separate. Restart it right away: the time between one run of
the script and the next is time without samples and lowers the `coverage`, which is computed over the calendar of
the whole file, from the first line to the last, and not only within each run. The summary must have a coverage of
at least 90%. Do not reorder or merge files by hand: if the lines do not move forward in time (a run written before
an older one), or if the header of a run, even one without lines, has an `every` that is missing, not positive or
above 900 seconds, the `coverage` is `null` and `coverage_reason` says why. For the same reason `record` refuses
`--every` above 900: with such a long interval a gap of days would cost a single sample.

The source of the writes (disk counters or `pgpgout`) is chosen in the first samples of each run of the script and
stays the same until the next run: the disks win if they can be read at least once in the first three samples, and
`pgpgout` is fixed only if the disks cannot be read for three samples in a row (the first two have empty writes,
with the reason in the line). If even so a transient empty output lasts more than three samples, `summarize` says
the source is `pgpgout` (`source_per_run`): if step 4 said OK for the disks, restart the script, because the source
of that run no longer changes.

Write down in a text file, day by day, what happened: reboots, Android updates, the app being closed, the window
without the charger, the phone getting hot, the power mode selected in the app.

## 7. At the end

```bash
python3 measure.py summarize seven-days.jsonl > seven-days-summary.json
```

Check that `days` is at least 7: otherwise the measurement is not finished, carry on (restart `record` with the same
`--out`, the same `--serial` and a `--days` that covers what is missing, plus a margin) and redo the summary at the
end.

What the numbers in the summary mean:

| Field | What it says |
|---|---|
| `node_uptime_pct` | in how many samples the node process was there: **the main figure** |
| `uptime_coverage` | out of how many of the expected samples the uptime could be read (`samples_ps_read / expected_samples`) |
| `coverage_reason` | `null`, or why `coverage` and `uptime_coverage` are `null`: lines out of time order, `every` missing, not positive or above 900 s |
| `events.process_killed`, `events.phone_reboots` | how many times the node was killed, how many times the phone rebooted |
| `battery.pct_per_hour_unplugged` | how much battery (%) per hour in the hours without the charger |
| `flash_writes.mb_per_day` | MB written per day by the whole phone (not only by the node, and it is not flash wear) |
| `traffic.mb_per_day` | MB per day of the whole phone |
| `ram.process_rss_max_kb` | maximum RAM of the node |

There are no thresholds for the seven days: it only measures. The uptime is computed only on the samples that were
read: the hours without samples (Doze, adb unreachable) do not count. So it is only meaningful together with its
coverage. The coverage of the uptime is `uptime_coverage`, not `coverage`: a sample in which `ps` could not be read
is good for the other sources but does not say whether the node was there, so it counts for `coverage` and not for
`uptime_coverage`.

To share the results, open an issue (or attach to an existing one) with `ten-minutes.jsonl`, `seven-days.jsonl`, the
two summaries and the notes. The files contain the model, the Android version and a hash of the serial, not the
serial; no personal data. If `unread_sources` in the summary is not `{}`, say which sources are missing and why: a
single failed read in seven days (for example an empty `dumpsys battery`) is enough for it to appear. The reason is
in the `errors` of the samples in the data file.

## What this measurement does not tell

- Writes and traffic are those of the whole phone: on a phone used every day the node is part of the total. Where
  Android denies the disk counters to the adb shell (it happens in the Android 11 emulator), the writes come from
  `pgpgout` in `/proc/vmstat`, which counts all writes submitted to block devices. Read in the Linux source (not in
  that of the Android kernels, which have their own patches): dm-crypt encryption is not counted twice, but from
  version 6.3 writes to zram, which is RAM and not flash, are counted too, and those of loop devices probably twice.
  So it can overestimate; the summary says so in the note on the writes, and `check` with a `NOTE` line.
- A node started from an AssumeUTXO snapshot, in the first days, also validates the old chain in the background: the
  first days write and download more than a node at steady state. The notes say when the validation finished, if the
  app shows it.
- adb over Wi-Fi keeps the Wi-Fi on and wakes the phone every five minutes: the measured battery is a little worse
  than the real one.
- The script has been tested with a fake adb (`tools/test_measure.py`, `tools/fake_adb.py`) and with an Android 11
  emulator in Docker, not yet with a real phone: the first person who uses it is its first real test. The emulator
  does not test adb over Wi-Fi, the battery (it is simulated) or Pocket Node (the APK is ARM64 only).

To run the tests: `cd tools && python3 -m unittest test_measure` (a few minutes; they need a POSIX `sh`).
