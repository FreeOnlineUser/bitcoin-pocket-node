"""Tests of the measurement script with a fake adb (fake_adb.py): no real phone."""

import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
import unittest.mock
from pathlib import Path

import measure

HERE = Path(__file__).resolve().parent
FAKE = [sys.executable, str(HERE / "fake_adb.py")]
DISKSTATS = "cat /proc/diskstats"
SYSBLOCK = measure.SYSBLOCK


def base_state(**changes):
    s = {"mode": "ok", "uptime": 1000.0, "ram_total_kb": 8_000_000, "ram_available_kb": 3_000_000,
         "process": {"pid": 4242, "rss_kb": 900_000}, "sectors": 1_000_000, "rx": 5_000_000, "tx": 1_000_000,
         "level": 80, "plugged": False, "temperature_dc": 310}
    s.update(changes)
    return s


class Base(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.file = Path(self.dir.name) / "state.json"
        os.environ["FAKE_ADB_STATE"] = str(self.file)
        self.adb = measure.Adb(FAKE)

    def tearDown(self):
        self.dir.cleanup()
        os.environ.pop("FAKE_ADB_STATE", None)

    def write(self, **changes):
        self.file.write_text(json.dumps(base_state(**changes)), encoding="utf-8")

    def sample(self, t, **changes):
        self.write(**changes)
        return measure.sample(self.adb, now=lambda: t)


class TestReading(Base):
    def test_ram_total_available_and_of_the_process(self):
        c = self.sample(0)
        self.assertEqual(c["ram"], {"total_kb": 8_000_000, "available_kb": 3_000_000})
        self.assertEqual(c["process"], {"pid": 4242, "rss_kb": 900_000})

    def test_ram_without_node_process(self):
        c = self.sample(0, process=None)
        self.assertIsNone(c["process"])
        self.assertTrue(c["ps_read"])

    def test_node_process_is_not_confused_with_logcat_containing_its_name(self):
        extra = ["  777 5000 logcat -s libbitcoind", "  778 6000 /system/bin/sh -c echo libbitcoind"]
        self.assertEqual(self.sample(0, extra_processes=extra)["process"], {"pid": 4242, "rss_kb": 900_000})
        self.assertIsNone(self.sample(0, extra_processes=extra, process=None)["process"])

    def test_flash_writes_count_the_disk_not_the_partitions_or_loops(self):
        self.assertEqual(self.sample(0, sectors=1_000_000)["sectors_written"], 1_000_000)

    def test_flash_writes_of_several_disks_add_up(self):
        self.assertEqual(self.sample(0, disks=[["sda", 100], ["sdb", 250]])["sectors_written"], 350)

    def test_network_traffic_per_interface_without_loopback(self):
        c = self.sample(0, rx=123, tx=456)
        self.assertEqual(c["network"], {"wlan0": {"rx": 123, "tx": 456}})

    def test_network_traffic_several_interfaces_stay_separate(self):
        i = {"wlan0": {"rx": 1, "tx": 2}, "rmnet_data0": {"rx": 30, "tx": 40}, "rmnet_ipa0": {"rx": 30, "tx": 40}}
        self.assertEqual(self.sample(0, interfaces=i)["network"], i)

    def test_battery_level_temperature_and_plugged(self):
        b = self.sample(0, level=55, plugged=True, temperature_dc=402)["battery"]
        self.assertEqual((b["level"], b["temperature_dc"], b["plugged"], b["usb"]), (55, 402, True, False))

    def test_battery_voltage_charge_and_status_if_present(self):
        b = self.sample(0, voltage_mv=3900, charge_uah=3_000_000, battery_status=3)["battery"]
        self.assertEqual((b["voltage_mv"], b["charge_uah"], b["status"]), (3900, 3_000_000, 3))

    def test_battery_phone_powered_via_usb_is_plugged(self):
        b = self.sample(0, usb=True)["battery"]
        self.assertTrue(b["plugged"] and b["usb"])

    def test_battery_charging_by_status_even_without_flag(self):
        self.assertTrue(self.sample(0, battery_status=2)["battery"]["plugged"])


class TestPermissionsAndOutputs(Base):
    def test_read_denied_by_permissions_does_not_lose_the_sample(self):
        c = self.sample(0, denied=[DISKSTATS], sectors=777)
        self.assertEqual(c["sectors_written"], 777)  # the /sys/block alternative answers
        c = self.sample(0, denied=[DISKSTATS, SYSBLOCK])
        self.assertIsNone(c["sectors_written"])
        self.assertIn("writes", c["errors"])
        self.assertEqual(c["ram"]["total_kb"], 8_000_000)
        self.assertIsNotNone(c["network"])

    def test_denied_battery_read_leaves_the_other_sources(self):
        c = self.sample(0, denied=["dumpsys battery"])
        self.assertIsNone(c["battery"])
        self.assertIn("battery", c["errors"])
        self.assertEqual(c["sectors_written"], 1_000_000)

    def test_summary_with_denied_writes_says_null_not_zero(self):
        a = self.sample(0, denied=[DISKSTATS, SYSBLOCK])
        b = self.sample(600, uptime=1600, denied=[DISKSTATS, SYSBLOCK])
        r = measure.summarize([a, b])
        self.assertIsNone(r["flash_writes"]["total_bytes"])
        self.assertEqual(r["unread_sources"], {"writes": 2})

    def test_empty_output_of_a_source_does_not_lose_the_sample(self):
        for cmd, field in (("cat /proc/meminfo", "ram"), (DISKSTATS, "sectors_written"), ("cat /proc/net/dev", "network"),
                           ("dumpsys battery", "battery")):
            c = self.sample(0, empty=[cmd, SYSBLOCK])
            self.assertIsNone(c[field], cmd)
            self.assertIn("errors", c)

    def test_truncated_output_of_a_source_does_not_raise_indexerror(self):
        for cmd in ("cat /proc/meminfo", "cat /proc/net/dev", "dumpsys battery"):
            c = self.sample(0, truncated=[cmd, SYSBLOCK])
            self.assertIn("errors", c, cmd)

    def test_empty_uptime_output_is_an_adb_error_not_an_indexerror(self):
        self.write(empty=["cat /proc/uptime"])
        with self.assertRaises(measure.AdbError):
            measure.sample(self.adb)

    def test_empty_output_of_everything_is_an_adb_error(self):
        self.write(empty=["cat /proc/meminfo", DISKSTATS, SYSBLOCK, "cat /proc/net/dev", "dumpsys battery"])
        with self.assertRaisesRegex(measure.AdbError, "no source"):
            measure.sample(self.adb)

    def test_empty_ps_output_does_not_say_the_node_is_dead(self):
        c = self.sample(0, empty=["ps -A -o PID,RSS,ARGS"])
        self.assertFalse(c["ps_read"])
        self.assertIsNone(c["process"])

    def test_record_does_not_stop_with_an_adb_giving_empty_or_truncated_outputs(self):
        out = Path(self.dir.name) / "data.jsonl"
        clock = iter(range(0, 10_000, 10))
        n = iter(range(100))

        def sleep(_s):
            i = next(n)
            self.write(empty=["cat /proc/uptime"] if i == 1 else [], truncated=["cat /proc/net/dev"] if i == 2 else [])

        self.write()
        measure.record(self.adb, out, every=1, days=500 / 86400, process="libbitcoind", now=lambda: next(clock),
                       sleep=sleep)
        rows = [json.loads(x) for x in out.read_text().splitlines()]
        self.assertTrue(any("error" in r for r in rows))
        self.assertGreater(len([r for r in rows if "uptime_s" in r]), 3)


class TestSummary(Base):
    def day(self, **after):
        a = self.sample(0)
        b = self.sample(86400, uptime=1000 + 86400, sectors=1_000_000 + 2_000_000, rx=5_000_000 + 30_000_000,
                        tx=1_000_000 + 10_000_000, level=68, **after)
        return measure.summarize([a, b])

    def test_flash_writes_per_day_and_they_are_not_wear(self):
        r = self.day()
        self.assertEqual(r["flash_writes"]["total_bytes"], 2_000_000 * 512)
        self.assertEqual(r["flash_writes"]["mb_per_day"], 1024.0)
        self.assertIn("not flash wear", r["flash_writes"]["note"])

    def test_traffic_per_day_rx_and_tx(self):
        r = self.day()
        self.assertEqual((r["traffic"]["rx_bytes"], r["traffic"]["tx_bytes"]), (30_000_000, 10_000_000))
        self.assertEqual(r["traffic"]["mb_per_day"], 40.0)

    def test_battery_discharge_only_with_phone_unplugged(self):
        r = self.day()
        self.assertEqual(r["battery"]["discharge_pct_total_unplugged"], 12)
        self.assertEqual(r["battery"]["pct_per_hour_unplugged"], 0.5)
        c = self.sample(0, plugged=True)
        d = self.sample(3600, uptime=4600, level=100, plugged=True)
        self.assertIsNone(measure.summarize([c, d])["battery"]["pct_per_hour_unplugged"])

    def test_battery_phone_via_usb_gives_no_discharge_and_says_so(self):
        samples = [self.sample(i * 300, uptime=1000 + i * 300, level=80 - i, usb=True) for i in range(6)]
        b = measure.summarize(samples)["battery"]
        self.assertIsNone(b["pct_per_hour_unplugged"])
        self.assertEqual(b["discarded_pairs"]["charging"], 5)
        self.assertGreater(b["hours_plugged"], 0)
        self.assertIn("Wi-Fi", b["warning"])

    def test_battery_recharge_between_two_unplugged_samples_gives_no_negative_discharge(self):
        levels = [80, 79, 78, 90, 89]  # at 90 a recharge that happened in the gap between two unplugged samples
        samples = [self.sample(i * 300, uptime=1000 + i * 300, level=v) for i, v in enumerate(levels)]
        b = measure.summarize(samples)["battery"]
        self.assertEqual(b["discharge_pct_total_unplugged"], 3)
        self.assertEqual(b["discarded_pairs"]["level_rising"], 1)
        self.assertGreater(b["pct_per_hour_unplugged"], 0)

    def test_battery_long_gap_between_two_samples_does_not_count(self):
        t = [0, 300, 600, 600 + 6 * 3600, 600 + 6 * 3600 + 300]
        samples = [self.sample(x, uptime=1000 + x, level=80 - i) for i, x in enumerate(t)]
        b = measure.summarize(samples)["battery"]
        self.assertEqual(b["discarded_pairs"]["gap"], 1)
        self.assertEqual(b["discharge_pct_total_unplugged"], 3)

    def test_battery_charge_in_microampere_hours_if_available(self):
        a = self.sample(0, charge_uah=3_000_000)
        b = self.sample(3600, uptime=4600, level=79, charge_uah=2_950_000)
        self.assertEqual(measure.summarize([a, b])["battery"]["discharge_uah_unplugged"], 50_000)

    def test_ram_max_and_average_of_the_process(self):
        a = self.sample(0, process={"pid": 1, "rss_kb": 800_000})
        b = self.sample(60, uptime=1060, process={"pid": 1, "rss_kb": 1_000_000})
        r = measure.summarize([a, b])["ram"]
        self.assertEqual((r["process_rss_avg_kb"], r["process_rss_max_kb"]), (900_000, 1_000_000))

    def test_traffic_per_interface_if_one_restarts_from_zero_it_does_not_count_the_others(self):
        a = self.sample(0, interfaces={"wlan0": {"rx": 1_000_000_000, "tx": 5}, "rmnet_data0": {"rx": 100, "tx": 100}})
        b = self.sample(300, uptime=1300, interfaces={"wlan0": {"rx": 10, "tx": 5}, "rmnet_data0": {"rx": 110, "tx": 100}})
        t = measure.summarize([a, b])["traffic"]
        self.assertEqual(t["per_interface"]["rmnet_data0"], {"rx": 10, "tx": 0})
        self.assertEqual(t["per_interface"]["wlan0"], {"rx": 10, "tx": 0})  # restarts from 0: counts 10, not 10^9
        self.assertEqual(t["rx_bytes"], 20)

    def test_traffic_interface_born_after_the_first_sample_counts_from_its_zero(self):
        a = self.sample(0, interfaces={"wlan0": {"rx": 100, "tx": 0}})
        b = self.sample(300, uptime=1300, interfaces={"wlan0": {"rx": 100, "tx": 0}, "rmnet_data0": {"rx": 50, "tx": 7}})
        self.assertEqual(measure.summarize([a, b])["traffic"]["per_interface"]["rmnet_data0"], {"rx": 50, "tx": 7})

    def test_counters_reset_after_phone_reboot(self):
        a = self.sample(0, uptime=50_000, sectors=9_000_000, rx=90_000_000, tx=9_000_000)
        b = self.sample(600, uptime=30, sectors=4_000, rx=2_000, tx=1_000)  # rebooted: everything restarts from zero
        r = measure.summarize([a, b])
        self.assertEqual(r["events"]["phone_reboots"], 1)
        self.assertEqual(r["events"]["counters_reset"], 3)
        self.assertEqual(r["flash_writes"]["total_bytes"], 4_000 * 512)  # neither a negative nor a huge number
        self.assertEqual(r["traffic"]["rx_bytes"], 2_000)

    def test_reboot_with_new_counter_higher_than_the_old_counts_the_new_value(self):
        a = self.sample(0, uptime=500.0, sectors=1_000)
        b = self.sample(3600, uptime=200.0, sectors=5_000)  # rebooted, and the counter is already higher
        r = measure.summarize([a, b])
        self.assertEqual(r["flash_writes"]["total_bytes"], 5_000 * 512)
        self.assertGreaterEqual(r["events"]["counters_reset"], 1)

    def test_reboot_inside_a_gap_with_higher_uptime_is_seen_from_the_boot_time(self):
        a = self.sample(0, uptime=1_000.0, sectors=1_000)
        b = self.sample(36_000, uptime=2_000.0, sectors=6_000)  # 10 hours later, uptime 2000 s: rebooted at t=34000
        r = measure.summarize([a, b])
        self.assertEqual(r["events"]["phone_reboots"], 1)
        self.assertEqual(r["flash_writes"]["total_bytes"], 6_000 * 512)

    def test_process_killed_pid_changed_without_reboot(self):
        a = self.sample(0, process={"pid": 10, "rss_kb": 1})
        b = self.sample(600, uptime=1600, process={"pid": 11, "rss_kb": 1})
        c = self.sample(1200, uptime=2200, process=None)
        r = measure.summarize([a, b, c])["events"]
        self.assertEqual((r["process_killed"], r["samples_without_process"], r["phone_reboots"]), (1, 1, 0))

    def test_process_killed_missing_for_one_sample_and_then_restarted_counts_one_kill(self):
        pid = [10, None, 11]
        samples = [self.sample(i * 600, uptime=1000 + i * 600, process=None if p is None else {"pid": p, "rss_kb": 1})
                   for i, p in enumerate(pid)]
        self.assertEqual(measure.summarize(samples)["events"]["process_killed"], 1)

    def test_process_after_a_phone_reboot_is_not_a_killed_process(self):
        a = self.sample(0, uptime=5000.0, process={"pid": 10, "rss_kb": 1})
        b = self.sample(600, uptime=100.0, process={"pid": 900, "rss_kb": 1})
        r = measure.summarize([a, b])["events"]
        self.assertEqual((r["process_killed"], r["phone_reboots"]), (0, 1))

    def test_node_uptime_share_of_samples_with_live_process_and_hours_without_data(self):
        t = [0, 300, 600, 900 + 4 * 3600, 1200 + 4 * 3600]
        alive = [True, True, False, True, True]
        samples = [self.sample(x, uptime=1000 + x, process={"pid": 1, "rss_kb": 1} if v else None)
                   for x, v in zip(t, alive, strict=True)]
        r = measure.summarize(samples)
        self.assertEqual(r["node"]["node_uptime_pct"], 80.0)
        self.assertAlmostEqual(r["hours_without_data"], 4.0, delta=0.1)

    def test_node_uptime_does_not_count_samples_where_ps_is_not_read(self):
        a = self.sample(0, process={"pid": 1, "rss_kb": 1})
        b = self.sample(300, uptime=1300, empty=["ps -A -o PID,RSS,ARGS"])
        self.assertEqual(measure.summarize([a, b])["node"]["node_uptime_pct"], 100.0)

    def test_summary_without_enough_samples(self):
        with self.assertRaises(ValueError):
            measure.summarize([self.sample(0)])


class TestRobustness(Base):
    def test_syntax_an_sh_c_command_with_separate_arguments_fails_as_on_a_real_phone(self):
        # adb joins the arguments with a space: `sh -c for f in ...` is a syntax error
        self.write()
        with self.assertRaises(measure.AdbError) as cm:
            self.adb.shell("sh", "-c", "for f in /sys/block/*/stat; do echo $f; cat $f; done")
        self.assertIn("syntax error", str(cm.exception))

    def test_syntax_valid_the_sys_block_alternative_really_runs_with_diskstats_denied(self):
        c = self.sample(0, denied=[DISKSTATS], disks=[["sda", 777]])
        self.assertEqual(c["sectors_written"], 777)
        self.assertNotIn("writes", c.get("errors", {}))

    def test_syntax_with_sh_n_the_alternative_command_is_valid(self):
        r = subprocess.run(["sh", "-n", "-c", measure.SYSBLOCK], capture_output=True, check=False)
        self.assertEqual(r.returncode, 0, r.stderr)

    def test_computer_clock_jumping_forward_is_not_a_reboot(self):
        # four samples; between the third and the fourth the computer clock jumps by 120 s (NTP, suspend)
        samples = [self.sample(t, uptime=1000.0 + k * 300, sectors=1_000_000 + k * 300)
                   for k, t in enumerate((0, 300, 600, 1020))]
        r = measure.summarize(samples)
        self.assertEqual(r["events"]["phone_reboots"], 0)
        self.assertEqual(r["events"]["counters_reset"], 0)
        self.assertEqual(r["flash_writes"]["total_bytes"], 900 * 512)

    def test_real_reboot_stays_a_reboot_even_with_the_clock_check(self):
        a = self.sample(0, uptime=5_000.0, sectors=1_000)
        b = self.sample(600, uptime=100.0, sectors=40)
        self.assertEqual(measure.summarize([a, b])["events"]["phone_reboots"], 1)

    def test_coverage_few_good_samples_and_many_error_rows_are_not_seven_valid_days(self):
        # header, 2 samples 7 days apart and 1,999 error rows
        h = {"type": "header", "t": 0, "every": 300, "model": "X", "adb": "adb"}
        rows = [h, self.sample(0), *[{"t": 100 + i, "error": "adb: no devices"} for i in range(1999)],
                self.sample(7 * 86400, uptime=1000.0 + 7 * 86400)]
        r = measure.summarize(rows)
        self.assertEqual(r["error_rows"], 1999)
        self.assertLess(r["coverage"], 0.01)
        self.assertGreater(r["hours_without_data"], 160)

    def test_coverage_a_measurement_without_gaps_is_one(self):
        h = {"type": "header", "t": 0, "every": 300, "model": "X", "adb": "adb"}
        rows = [h, *[self.sample(300 * k, uptime=1000.0 + 300 * k) for k in range(20)]]
        r = measure.summarize(rows)
        self.assertEqual((r["coverage"], r["expected_samples"], r["hours_without_data"]), (1.0, 20, 0))

    def test_coverage_record_writes_every_in_the_header(self):
        out = Path(self.dir.name) / "data.jsonl"
        self.write()
        clock = iter(range(0, 1000, 10))
        measure.record(self.adb, out, every=300, days=100 / 86400, process="libbitcoind", now=lambda: next(clock),
                       sleep=lambda _s: None)
        self.assertEqual(json.loads(out.read_text().splitlines()[0])["every"], 300)

    def test_truncated_output_last_row_of_the_file_does_not_break_the_summary(self):
        out = Path(self.dir.name) / "d.jsonl"
        rows = [json.dumps(self.sample(0)), json.dumps(self.sample(300, uptime=1300))]
        out.write_text("\n".join(rows) + '\n{"t": 600, "upti', encoding="utf-8")
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(measure.main(["summarize", str(out)]), 0)
        self.assertEqual(json.loads(buf.getvalue())["samples"], 2)

    def test_empty_output_unreadable_row_in_the_middle_is_a_clear_error(self):
        out = Path(self.dir.name) / "d.jsonl"
        out.write_text('{"t": 0}\nnot json\n{"t": 2}\n', encoding="utf-8")
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(measure.main(["summarize", str(out)]), 2)

    def test_adb_disconnected_is_not_confused_with_a_missing_command(self):
        # `sh: dumpsys: not found` concerns a single source, not the connection
        self.assertIsNone(measure.RE_CONNECTION.search("sh: dumpsys: not found"))
        self.assertTrue(measure.RE_CONNECTION.search("error: device 'X' not found"))

    def test_battery_dock_powered_counts_as_plugged(self):
        b = measure.read_battery("  AC powered: false\n  USB powered: false\n  Dock powered: true\n  level: 50\n")
        self.assertTrue(b["plugged"])

    def test_programming_error_is_not_hidden_among_read_errors(self):
        self.assertNotIn(TypeError, measure.READ_ERRORS)
        self.assertNotIn(KeyError, measure.READ_ERRORS)


class TestHeader(Base):
    def test_header_says_which_phone_the_data_comes_from(self):
        self.write(props={"ro.product.model": "ONEPLUS A6003", "ro.serialno": "ABC123", "ro.build.version.release": "9",
                          "ro.product.manufacturer": "OnePlus", "ro.build.version.sdk": "28"})
        h = measure.header(self.adb, now=lambda: 5.0)
        self.assertEqual((h["type"], h["serial_hash"], h["model"], h["android"], h["script_version"]),
                         ("header", measure.serial_hash("ABC123"), "ONEPLUS A6003", "9", measure.SCRIPT_VERSION))
        self.assertNotIn("ABC123", json.dumps(h))  # the real serial does not end up in the data
        self.assertIn("fake_adb.py", h["adb"])  # a file produced with the fake adb can be recognised

    def test_header_with_denied_property_says_null(self):
        self.write(denied=["getprop ro.serialno"])
        self.assertIsNone(measure.header(self.adb)["serial_hash"])

    def test_record_writes_one_header_per_run_and_the_summary_does_not_mix_runs(self):
        out = Path(self.dir.name) / "data.jsonl"
        self.write(props={"ro.serialno": "ABC123"}, uptime=1000.0, sectors=1_000_000)
        for start, sectors in ((0, 1_000_000), (10_000, 50)):  # second run: much lower counter
            clock = iter(range(start, start + 1000, 10))
            following = clock.__next__
            self.write(props={"ro.serialno": "ABC123"}, uptime=1000.0 + start, sectors=sectors)
            measure.record(self.adb, out, every=1, days=40 / 86400, process="libbitcoind", now=following,
                           sleep=lambda _s: None)
        rows = [json.loads(x) for x in out.read_text().splitlines()]
        self.assertEqual(sum(r.get("type") == "header" for r in rows), 2)
        r = measure.summarize(rows)
        self.assertEqual(r["script_runs"], 2)
        self.assertEqual(r["phones"], [measure.serial_hash("ABC123")])
        self.assertEqual([h["serial_hash"] for h in r["header"]], [measure.serial_hash("ABC123")] * 2)
        self.assertEqual(r["flash_writes"]["total_bytes"], 0)  # no fictitious jump between the two runs

    def test_summary_without_header_says_null(self):
        a, b = self.sample(0), self.sample(300, uptime=1300)
        self.assertIsNone(measure.summarize([a, b])["header"])

    def test_command_line_summarize_prints_days_and_error_rows(self):
        out = Path(self.dir.name) / "d.jsonl"
        rows = [self.sample(0), {"t": 100, "error": "adb: no devices"}, self.sample(86400, uptime=87400)]
        out.write_text("\n".join(json.dumps(x) for x in rows), encoding="utf-8")
        import contextlib
        import io
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            self.assertEqual(measure.main(["summarize", str(out)]), 0)
        r = json.loads(buf.getvalue())
        self.assertEqual((r["days"], r["error_rows"]), (1.0, 1))


class TestAdbErrors(Base):
    def test_adb_missing_clear_error(self):
        adb = measure.Adb(["/does/not/exist/adb"])
        with self.assertRaisesRegex(measure.AdbError, "adb not found"):
            measure.sample(adb)

    def test_phone_disconnected_clear_error(self):
        self.write(mode="no_phone")
        with self.assertRaisesRegex(measure.AdbError, "no devices"):
            measure.sample(self.adb)

    def test_phone_offline_clear_error(self):
        self.write(mode="offline")
        with self.assertRaisesRegex(measure.AdbError, "offline"):
            measure.sample(self.adb)

    def test_record_phone_disconnected_halfway_writes_the_gap_and_resumes(self):
        out = Path(self.dir.name) / "data.jsonl"
        clock = iter(range(0, 1000, 10))
        modes = iter(["no_phone", "ok", "ok"])

        def sleep(_s):
            self.write(mode=next(modes, "ok"))

        self.write()
        measure.record(self.adb, out, every=1, days=150 / 86400, process="libbitcoind", now=lambda: next(clock),
                       sleep=sleep)
        rows = [json.loads(x) for x in out.read_text().splitlines()]
        self.assertTrue(any("error" in r for r in rows))
        self.assertTrue(any("uptime_s" in r for r in rows))

    def test_command_line_adb_missing_exits_with_error(self):
        self.assertEqual(measure.main(["record", "--out", str(Path(self.dir.name) / "x"), "--adb", "/does/not/exist"]), 2)

    def test_command_line_with_denied_source_starts_anyway(self):
        self.write(denied=[DISKSTATS, SYSBLOCK])
        out = Path(self.dir.name) / "x.jsonl"
        with unittest.mock.patch.object(measure, "record", return_value=0):
            self.assertEqual(measure.main(["record", "--out", str(out), "--adb", " ".join(FAKE)]), 0)


class TestCoverageAndReboots(Base):
    """Coverage on a fixed grid, reboots seen from the sectors, and mutations that survived on the measurement."""

    def head(self, t, every=300):
        return {"type": "header", "t": t, "every": every, "model": "X", "adb": "adb"}

    def copies(self, **changes):
        """A single sample from the fake adb, then copies with different `t` and uptime: for long files, without a
        process for each read."""
        model = self.sample(0, **changes)
        return lambda t, uptime: {**model, "t": t, "uptime_s": uptime}

    def test_coverage_sampling_on_fixed_grid_slow_reads_do_not_lengthen_the_period(self):
        # `every` 60 and reads of 8 s each (6 reads, 48 s): the real period must stay 60 s
        clock = {"t": 1000.0}

        class SlowAdb(measure.Adb):
            def shell(self, *args):
                clock["t"] += 8
                return super().shell(*args)

        self.write()
        out = Path(self.dir.name) / "data.jsonl"

        def sleep(s):
            clock["t"] += max(s, 0)

        measure.record(SlowAdb(FAKE), out, every=60, days=20 * 60 / 86400, process="libbitcoind",
                       now=lambda: clock["t"], sleep=sleep)
        rows = [json.loads(x) for x in out.read_text().splitlines()]
        head, samples = rows[0], rows[1:]
        self.assertGreaterEqual(len(samples), 19)
        for c in samples[1:]:
            self.assertEqual((c["t"] - head["t"]) % 60, 0, c["t"])
        good, expected = measure._coverage(rows)
        self.assertEqual(good, expected)

    def test_coverage_a_delay_beyond_one_period_skips_lost_points_and_counts_them_missing(self):
        clock = {"t": 0.0}
        durations = iter([130, 5, 5, 5])  # the first read takes more than two periods

        class IrregularAdb(measure.Adb):
            def shell(self, *args):
                if args[:2] == ("cat", "/proc/uptime"):
                    clock["t"] += next(durations, 5)
                return super().shell(*args)

        self.write()
        out = Path(self.dir.name) / "data.jsonl"
        measure.record(IrregularAdb(FAKE), out, every=60, days=400 / 86400, process="libbitcoind",
                       now=lambda: clock["t"], sleep=lambda s: clock.__setitem__("t", clock["t"] + max(s, 0)))
        rows = [json.loads(x) for x in out.read_text().splitlines()]
        good, expected = measure._coverage(rows)
        self.assertGreater(expected, good)

    def test_coverage_run_without_any_good_sample_counts_the_expected(self):
        # a thousand error rows and then a good run do not give coverage 1.0
        rows = [self.head(0, 60), *[{"t": 60 * k, "error": "adb: no devices"} for k in range(10)],
                self.head(1000, 60), *[self.sample(1000 + 60 * k, uptime=100.0 + 60 * k) for k in range(5)]]
        r = measure.summarize(rows)
        # the 460 s between the last error row (540) and the second run (1000) count: 17 points in [0, 1000)
        self.assertEqual(measure._coverage(rows), (5, 17 + 5))
        self.assertEqual((r["coverage"], r["expected_samples"]), (0.227, 22))

    def test_coverage_trailing_error_rows_lower_the_coverage(self):
        # the case of adb over Wi-Fi lost after a reboot until the end
        rows = [self.head(0), *[self.sample(300 * k, uptime=1000.0 + 300 * k) for k in range(3)],
                *[{"t": 900 + 300 * k, "error": "adb: offline"} for k in range(8)]]
        self.assertEqual(measure._coverage(rows), (3, 11))
        self.assertEqual(measure.summarize(rows)["coverage"], round(3 / 11, 3))

    def test_coverage_without_every_in_the_header_is_null_and_not_the_median_of_the_intervals(self):
        old = {"type": "header", "t": 0, "model": "X", "adb": "adb"}
        rows = [old, self.sample(0), *[{"t": 100 + i, "error": "x"} for i in range(50)],
                self.sample(7 * 86400, uptime=1000.0 + 7 * 86400)]
        r = measure.summarize(rows)
        self.assertIsNone(r["coverage"])
        self.assertIsNone(r["expected_samples"])
        headless = [self.sample(0), self.sample(300, uptime=1300)]
        self.assertIsNone(measure.summarize(headless)["coverage"])

    def test_coverage_non_numeric_every_does_not_break_the_summary(self):
        for every in ("abc", None, True, 0, -5, [1]):
            rows = [self.head(0, every), self.sample(0), self.sample(300, uptime=1300)]
            self.assertIsNone(measure.summarize(rows)["coverage"], repr(every))

    def test_summary_days_are_the_sum_of_the_segments_not_the_span_between_first_and_last(self):
        # two runs of one day each, with five empty days in between
        rows = [self.head(0), self.sample(0), self.sample(86400, uptime=1000.0 + 86400),
                self.head(6 * 86400), self.sample(6 * 86400, uptime=50.0),
                self.sample(7 * 86400, uptime=50.0 + 86400)]
        self.assertEqual(measure.summarize(rows)["days"], 2.0)

    def test_coverage_two_runs_five_days_apart_count_the_gap_between_runs(self):
        # two runs of one day each, every 300 s, the second five days after the end of the first.
        # Before, the coverage was 1.0 (expected samples counted only inside each run) and the uptime 100%.
        day = 86400
        c = self.copies()
        first = [self.head(0), *[c(300 * k, 1000.0 + 300 * k) for k in range(289)]]
        second = [self.head(6 * day), *[c(6 * day + 300 * k, 50.0 + 300 * k) for k in range(289)]]
        r = measure.summarize(first + second)
        # expected: the points in [0, 6 days) of the first run (1728) plus the 289 of the second
        self.assertEqual(r["expected_samples"], 1728 + 289)
        self.assertEqual(r["coverage"], round(578 / 2017, 3))
        self.assertLess(r["coverage"], 0.5)
        self.assertEqual(r["hours_without_data"], 120.0)
        self.assertEqual(r["days"], 2.0)

    def test_coverage_runs_in_reverse_order_with_a_gap_are_not_worth_one(self):
        # seven days and then one day, with five days of gap in between, written in the file in reverse. Before, the
        # coverage was 1.0 (the gap ended "before" the first run and was not counted); now the expected are null
        day = 86400
        c = self.copies()
        seven = [self.head(0), *[c(300 * k, 1000.0 + 300 * k) for k in range(7 * 288 + 1)]]
        one = [self.head(12 * day), *[c(12 * day + 300 * k, 50.0 + 300 * k) for k in range(289)]]
        self.assertLess(measure.summarize(seven + one)["coverage"], 0.9)
        r = measure.summarize(one + seven)
        self.assertEqual(measure._coverage(one + seven), (len(seven) + len(one) - 2, None))
        self.assertIsNone(r["coverage"])
        self.assertIsNone(r["uptime_coverage"])
        self.assertIn("time order", r["coverage_reason"])
        self.assertIn(f"row {len(one) + 1}", r["coverage_reason"])
        self.assertIsNone(measure.summarize(seven + one)["coverage_reason"])

    def test_coverage_a_run_with_huge_every_before_a_gap_is_not_valid(self):
        # a run with `every` 1e7 and then five days of gap: the gap cost a single expected sample
        day = 86400
        c = self.copies()
        first = [self.head(0, 1e7), c(0, 1000.0), c(day, 1000.0 + day)]
        second = [self.head(6 * day), *[c(6 * day + 300 * k, 50.0 + 300 * k) for k in range(289)]]
        r = measure.summarize(first + second)
        self.assertIsNone(r["coverage"])
        self.assertIsNone(measure._coverage(first + second)[1])
        self.assertIn(f"above the maximum of {measure.MAX_EVERY} s", r["coverage_reason"])
        # at the limit (900 s) it is still valid, and the gap weighs
        at_limit = [self.head(0, 900), *[c(900 * k, 1000.0 + 900 * k) for k in range(97)], *second]
        r = measure.summarize(at_limit)
        self.assertIsNone(r["coverage_reason"])
        self.assertLess(r["coverage"], 0.5)

    def test_coverage_header_only_run_with_huge_every_before_a_gap_is_not_valid(self):
        # the run has no rows, but its `every` 1e7 would make the gap until the next one cost a single sample
        day = 86400
        c = self.copies()
        second = [self.head(6 * day), *[c(6 * day + 300 * k, 50.0 + 300 * k) for k in range(289)]]
        rows = [self.head(0, 1e7)] + second
        r = measure.summarize(rows)
        self.assertIsNone(r["coverage"])
        self.assertIsNone(r["uptime_coverage"])
        self.assertIn(f"above the maximum of {measure.MAX_EVERY} s", r["coverage_reason"])
        self.assertIsNone(measure._coverage(rows)[1])

    def test_coverage_header_only_run_with_every_none_says_why(self):
        c = self.copies()
        rows = [self.head(0, None), self.head(86400), *[c(86400 + 300 * k, 50.0 + 300 * k) for k in range(5)]]
        r = measure.summarize(rows)
        self.assertIsNone(r["coverage"])
        self.assertIn("row 1:", r["coverage_reason"])
        self.assertIn("numeric `every` greater than zero", r["coverage_reason"])

    def test_coverage_samples_without_header_says_why(self):
        # without a header at the top the coverage is null and the reason says so
        c = self.copies()
        r = measure.summarize([c(300 * k, 50.0 + 300 * k) for k in range(5)])
        self.assertIsNone(r["coverage"])
        self.assertIn("samples before a header", r["coverage_reason"] or "")

    def test_coverage_every_missing_or_not_positive_says_why(self):
        for every in (None, 0, -300):
            rows = [self.head(0, every), self.sample(0), self.sample(300, uptime=1300)]
            r = measure.summarize(rows)
            self.assertIsNone(r["coverage"], repr(every))
            self.assertIn("numeric `every` greater than zero", r["coverage_reason"], repr(every))

    def test_coverage_a_run_restarted_right_away_does_not_lose_expected_samples(self):
        # script restarted at the next grid point: no extra expected sample
        c = self.copies()
        first = [self.head(0), *[c(300 * k, 1000.0 + 300 * k) for k in range(10)]]
        second = [self.head(3000), *[c(3000 + 300 * k, 4000.0 + 300 * k) for k in range(10)]]
        r = measure.summarize(first + second)
        self.assertEqual((r["coverage"], r["expected_samples"], r["hours_without_data"]), (1.0, 20, 0))

    def test_uptime_coverage_is_samples_with_ps_read_over_expected(self):
        # 10 good samples out of 10 expected, but in 3 `ps` was not read: coverage 1.0, uptime coverage 0.7
        read, not_read = self.copies(), self.copies(empty=["ps -A -o PID,RSS,ARGS"])
        rows = [self.head(0), *[(not_read if k % 3 == 1 else read)(300 * k, 1000.0 + 300 * k) for k in range(10)]]
        r = measure.summarize(rows)
        self.assertEqual(r["node"]["samples_ps_read"], 7)
        self.assertEqual((r["coverage"], r["expected_samples"]), (1.0, 10))
        self.assertEqual(r["uptime_coverage"], 0.7)
        self.assertEqual(r["node"]["uptime_coverage"], 0.7)
        self.assertEqual(r["node_uptime_pct"], 100.0)

    def test_summary_row_without_t_or_sample_without_uptime_is_a_clear_error_not_a_keyerror(self):
        good = [self.sample(0), self.sample(300, uptime=1300)]
        with self.assertRaisesRegex(ValueError, "row 2"):
            measure.summarize([good[0], {"error": "x"}, good[1]])
        no_uptime = {k: v for k, v in good[1].items() if k != "uptime_s"}
        with self.assertRaisesRegex(ValueError, "uptime_s"):
            measure.summarize([good[0], no_uptime])
        out = Path(self.dir.name) / "d.jsonl"
        out.write_text("\n".join(json.dumps(x) for x in [good[0], no_uptime]), encoding="utf-8")
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(measure.main(["summarize", str(out)]), 2)

    def test_summary_broken_row_in_the_middle_is_an_error_even_with_many_samples(self):
        # an earlier version of this test passed for the wrong reason (fewer than two samples were left)
        out = Path(self.dir.name) / "d.jsonl"
        good = [json.dumps(self.sample(300 * k, uptime=1000.0 + 300 * k)) for k in range(4)]
        out.write_text("\n".join([*good[:2], "not json", *good[2:]]) + "\n", encoding="utf-8")
        with contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(measure.main(["summarize", str(out)]), 2)
        self.assertIn("row 3", err.getvalue())

    def test_battery_pair_across_a_reboot_does_not_count_as_discharge(self):
        a = self.sample(0, uptime=5000.0, level=80, sectors=1_000)
        b = self.sample(600, uptime=100.0, level=70, sectors=40)
        r = measure.summarize([a, b])
        self.assertEqual(r["events"]["phone_reboots"], 1)
        self.assertEqual(r["battery"]["discarded_pairs"]["reboot"], 1)
        self.assertEqual(r["battery"]["discharge_pct_total_unplugged"], 0)

    def test_reboot_with_boot_time_moved_slightly_is_seen_from_sectors_restarting(self):
        # uptime 30 s, reboot, uptime 50 s: neither the uptime nor the boot time show it, the sectors do
        a = self.sample(0, uptime=30.0, sectors=1_000_000)
        b = self.sample(20, uptime=50.0, sectors=1_000)
        r = measure.summarize([a, b])
        self.assertEqual(r["events"]["phone_reboots"], 1)
        self.assertEqual(r["events"]["reboots_without_uptime_drop"], 1)
        smooth = measure.summarize([a, self.sample(20, uptime=50.0, sectors=1_000_100)])
        self.assertEqual(smooth["events"]["phone_reboots"], 0)

    def test_header_the_adb_command_does_not_carry_the_serial_after_s(self):
        self.write(props={"ro.serialno": "XYZ999"})
        adb = measure.Adb([*FAKE, "-s", "SERIAL-IN-CLEAR"])
        head = measure.header(adb, serial="SERIAL-IN-CLEAR")
        self.assertNotIn("SERIAL-IN-CLEAR", json.dumps(head))
        self.assertIn("fake_adb.py", head["adb"])
        self.assertEqual(measure.command_without_serial(["adb", "-s", "ABC", "-d"]), "adb -s <serial> -d")

    def test_header_the_summary_gives_model_version_every_adb_and_no_unread_source(self):
        # `header` is the object, or the list if there is more than one run
        out = Path(self.dir.name) / "data.jsonl"
        for start in (0, 10_000):
            clock = iter(range(start, start + 1000, 10))
            self.write(props={"ro.serialno": "ABC123", "ro.product.model": "ONEPLUS A6003"}, uptime=1000.0 + start)
            measure.record(self.adb, out, every=10, days=40 / 86400, process="libbitcoind", now=clock.__next__,
                           sleep=lambda _s: None)
        r = measure.summarize([json.loads(x) for x in out.read_text().splitlines()])
        heads = r["header"]
        self.assertIsInstance(heads, list)
        self.assertEqual(len(heads), 2)
        for h in heads:
            self.assertEqual(h["model"], "ONEPLUS A6003")
            self.assertGreaterEqual(h["script_version"], 3)
            self.assertIsInstance(h["every"], (int, float))
            self.assertIn("adb", h)
        self.assertEqual(r["unread_sources"], {})
        self.assertIsInstance(r["coverage"], float)


class TestDisksAndValidation(Base):
    """Disks that disappear, hand-edited files, option validation, and mutations that survived on the measurement."""

    def test_sd_card_removed_without_reboot_is_not_a_reboot_and_does_not_recount_traffic(self):
        a = self.sample(0, disks=[["sda", 1000], ["sdb", 500_000]], rx=5_000_000)
        b = self.sample(300, uptime=1300.0, disks=[["sda", 1100]], rx=5_000_100)
        r = measure.summarize([a, b])
        self.assertEqual(r["events"]["phone_reboots"], 0)
        self.assertEqual(r["events"]["counters_reset"], 0)
        self.assertEqual(r["traffic"]["rx_bytes"], 100)
        self.assertEqual(r["flash_writes"]["total_bytes"], 100 * 512)

    def test_truncated_diskstats_output_is_not_a_reboot(self):
        a = self.sample(0, disks=[["sda", 1000], ["sdb", 9000]])
        b = self.sample(300, uptime=1300.0, disks=[["sda", 1200]])
        self.assertEqual(measure.summarize([a, b])["events"]["phone_reboots"], 0)

    def test_a_disk_restarting_from_zero_stays_a_reboot_even_if_the_sum_rises(self):
        a = self.sample(0, uptime=30.0, disks=[["sda", 1000], ["sdb", 100]])
        b = self.sample(20, uptime=50.0, disks=[["sda", 10], ["sdb", 900]])
        self.assertEqual(measure.summarize([a, b])["events"]["phone_reboots"], 1)

    def test_normal_reboot_is_not_without_uptime_drop_one_from_time_or_sectors_is(self):
        # `reboots_without_uptime_drop` is the only signal of the stated limit: it counts only reboots the uptime misses
        normal = measure.summarize([self.sample(0, uptime=5000.0), self.sample(600, uptime=100.0)])
        self.assertEqual(normal["events"]["phone_reboots"], 1)
        self.assertEqual(normal["events"]["reboots_without_uptime_drop"], 0)
        from_time = measure.summarize([self.sample(0, uptime=30.0), self.sample(600, uptime=100.0)])
        self.assertEqual(from_time["events"]["phone_reboots"], 1)
        self.assertEqual(from_time["events"]["reboots_without_uptime_drop"], 1)

    def test_every_zero_negative_or_above_900_is_refused_by_the_command_line(self):
        for every in ("0", "-1", "nan", "inf", "abc", "901", "1e7"):
            with self.subTest(every=every), contextlib.redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as c:
                measure.main(["record", "--out", str(Path(self.dir.name) / "x"), "--every", every])
            self.assertEqual(c.exception.code, 2)
            self.assertIn("--every", err.getvalue())

    def test_rows_edited_by_hand_give_a_clear_error_with_exit_2(self):
        good = [self.sample(0), self.sample(300, uptime=1300.0)]
        broken = {
            "battery without level": {"battery": {"plugged": False}},
            "battery without plugged": {"battery": {"level": 50}},
            "network list": {"network": ["wlan0"]},
            "interface without rx": {"network": {"wlan0": {"tx": 5}}},
            "process without pid": {"process": {"rss_kb": 5}},
            "sectors text": {"sectors_written": "many"},
            "disks list": {"sectors_per_disk": [1, 2]},
            "ram without total": {"ram": {"available_kb": 1}},
            "battery without temperature": {"battery": {"level": 50, "plugged": False}},
            "temperature text": {"battery": {"level": 50, "plugged": False, "temperature_dc": "hot"}},
            "charge_uah text": {"battery": {"level": 50, "plugged": False, "temperature_dc": 300, "charge_uah": "lots"}},
            "errors number": {"errors": 3},
        }
        for name, change in broken.items():
            rows = [good[0], {**good[1], **change}]
            with self.subTest(name), self.assertRaisesRegex(ValueError, "row 2"):
                measure.summarize(rows)
            out = Path(self.dir.name) / "d.jsonl"
            out.write_text("\n".join(json.dumps(x) for x in rows) + "\n", encoding="utf-8")
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(measure.main(["summarize", str(out)]), 2, name)

    def test_the_serial_attached_to_s_does_not_end_up_in_the_header(self):
        self.assertEqual(measure.command_without_serial(["adb", "-sABC123", "-d"]), "adb -s<serial> -d")
        self.write(props={"ro.serialno": "XYZ999"})
        head = measure.header(measure.Adb([*FAKE, "-sSERIAL-IN-CLEAR"]))
        self.assertNotIn("SERIAL-IN-CLEAR", json.dumps(head))

    def test_trial_sample_slow_compared_to_every_says_to_increase_every(self):
        self.write()
        out = Path(self.dir.name) / "x.jsonl"
        argv = ["record", "--out", str(out), "--adb", " ".join(FAKE), "--every", "60"]
        real = measure.time.monotonic
        for duration, warning in ((45.0, True), (5.0, False)):
            times = iter([100.0, 100.0 + duration])
            with self.subTest(duration=duration), contextlib.redirect_stderr(io.StringIO()) as err:
                measure.time.monotonic = lambda v=times: next(v)
                try:
                    with unittest.mock.patch.object(measure, "record", return_value=0):
                        self.assertEqual(measure.main(argv), 0)
                finally:
                    measure.time.monotonic = real
            self.assertEqual("--every" in err.getvalue() and "takes" in err.getvalue(), warning, err.getvalue())

    def test_a_bug_in_the_script_is_not_hidden_in_sample_or_in_record(self):
        self.write()
        original = measure.read_netdev
        for exception in (KeyError("x"), TypeError("y")):
            measure.read_netdev = lambda _t, e=exception: (_ for _ in ()).throw(e)
            try:
                with self.subTest(exception=type(exception).__name__), self.assertRaises(type(exception)):
                    measure.sample(self.adb, now=lambda: 0)
            finally:
                measure.read_netdev = original
        measure.read_netdev = lambda _t: (_ for _ in ()).throw(ValueError("truncated"))
        try:
            self.assertIn("network", measure.sample(self.adb, now=lambda: 0)["errors"])
        finally:
            measure.read_netdev = original
        real_sample = measure.sample
        measure.sample = lambda *_a, **_k: (_ for _ in ()).throw(TypeError("bug"))
        try:
            with self.assertRaises(TypeError):
                measure.record(self.adb, Path(self.dir.name) / "r.jsonl", every=10, days=100 / 86400, process="x",
                               now=iter([0, 0, 0, 0, 0]).__next__, sleep=lambda _s: None)
        finally:
            measure.sample = real_sample

    def test_summary_has_the_main_fields_at_the_top(self):
        # `node_uptime_pct` and `hours_unplugged` at the top level, and `phones` (serial hashes)
        a = self.sample(0)
        b = self.sample(3600, uptime=4600.0, level=79)
        r = measure.summarize([{"type": "header", "t": 0, "every": 3600, "serial_hash": "aaa"}, a, b])
        self.assertEqual(r["node_uptime_pct"], 100.0)
        self.assertEqual(r["hours_unplugged"], 1.0)
        self.assertEqual(r["phones"], ["aaa"])
        without = measure.summarize([self.sample(0, process=None), self.sample(3600, uptime=4600.0, process=None)])
        self.assertEqual(without["node_uptime_pct"], 0.0)
        two = measure.summarize([{"type": "header", "t": 0, "every": 3600, "serial_hash": "aaa"}, a, b,
                                 {"type": "header", "t": 9000, "every": 3600, "serial_hash": "bbb"},
                                 self.sample(9000, uptime=100.0), self.sample(12600, uptime=3700.0)])
        self.assertEqual(two["phones"], ["aaa", "bbb"])


class TestTruncatedFirstSample(Base):
    """A disk missing from the first sample, and the validation of --days."""

    def test_truncated_first_sample_does_not_count_the_whole_counter_of_the_disk_appearing_later(self):
        a = self.sample(0, disks=[["sdb", 1000]])  # truncated /proc/diskstats output: sda is missing
        b = self.sample(300, uptime=1300.0, disks=[["sdb", 1100], ["sda", 10_000_000]])
        r = measure.summarize([a, b])
        self.assertEqual(r["flash_writes"]["total_bytes"], 100 * 512)

    def test_a_small_disk_appearing_later_still_counts_entirely(self):
        a = self.sample(0, disks=[["sda", 1000]])
        b = self.sample(300, uptime=1300.0, disks=[["sda", 1100], ["sdb", 5000]])  # card just inserted
        self.assertEqual(measure.summarize([a, b])["flash_writes"]["total_bytes"], 5100 * 512)

    def test_days_zero_negative_or_non_numeric_are_refused(self):
        for days in ("0", "-1", "nan", "inf", "abc"):
            with self.subTest(days=days), contextlib.redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as c:
                measure.main(["record", "--out", str(Path(self.dir.name) / "x"), "--days", days])
            self.assertEqual(c.exception.code, 2)
            self.assertIn("--days", err.getvalue())


class TestAppearedDisks(Base):
    """The summary says what the threshold decided, and a null `errors`."""

    def test_the_summary_says_which_disks_appearing_later_were_ignored_and_which_counted(self):
        a = self.sample(0, disks=[["sdb", 1000]])
        b = self.sample(300, uptime=1300.0, disks=[["sdb", 1100], ["sda", 10_000_000], ["sdc", 5000]])
        fw = measure.summarize([a, b])["flash_writes"]
        self.assertEqual(fw["disks_appeared_later"], {
            "sda": {"counted_bytes": 0, "ignored_bytes": 10_000_000 * 512},
            "sdc": {"counted_bytes": 5000 * 512, "ignored_bytes": 0}})
        self.assertEqual(fw["total_bytes"], (100 + 5000) * 512)
        self.assertIn("threshold", fw["note_disks_appeared_later"])

    def test_without_disks_appearing_later_the_list_is_empty(self):
        a = self.sample(0, disks=[["sda", 1000]])
        b = self.sample(300, uptime=1300.0, disks=[["sda", 1100]])
        self.assertEqual(measure.summarize([a, b])["flash_writes"]["disks_appeared_later"], {})

    def test_null_errors_in_a_hand_edited_file_does_not_break_the_summary(self):
        a = self.sample(0)
        b = self.sample(300, uptime=1300.0)
        a["errors"] = None
        b["errors"] = None
        self.assertEqual(measure.summarize([a, b])["unread_sources"], {})


class TestWritesFromVmstat(Base):
    """Android 11 (emulator) denies the adb shell both /proc/diskstats and /sys/block/*/stat."""

    def test_flash_writes_from_vmstat_when_diskstats_and_sys_block_are_denied(self):
        c = self.sample(0, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=1000)
        self.assertEqual(c["sectors_per_disk"], {"pgpgout": 2000})
        self.assertEqual(c["sectors_written"], 2000)
        self.assertNotIn("errors", c)

    def test_flash_writes_from_vmstat_in_the_summary_with_the_note(self):
        a = self.sample(0, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=1000)
        b = self.sample(600, uptime=1600, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=3000)
        r = measure.summarize([a, b])
        self.assertEqual(r["flash_writes"]["total_bytes"], 2000 * 1024)
        self.assertIn("vmstat", r["flash_writes"]["note"])
        self.assertEqual(r["unread_sources"], {})

    def test_flash_writes_vmstat_reset_by_reboot(self):
        a = self.sample(0, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=500_000)
        b = self.sample(600, uptime=100, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=50)
        r = measure.summarize([a, b])
        self.assertEqual(r["events"]["phone_reboots"], 1)
        self.assertEqual(r["flash_writes"]["total_bytes"], 50 * 1024)

    def test_flash_writes_all_three_denied(self):
        c = self.sample(0, denied=[DISKSTATS, SYSBLOCK, "cat /proc/vmstat"], pgpgout_kb=1000)
        self.assertIsNone(c["sectors_written"])
        self.assertIn("/proc/vmstat", c["errors"]["writes"])


class TestOneWriteSourcePerRun(Base):
    """The source of the writes is one per run; `check` says when it is pgpgout."""

    def alternating(self, pgpgout_kb, at=(2, 8), n=10):
        """n samples, 1000 sectors written to the disk between one and the next and 3000 in pgpgout (which also counts
        other things); in the samples `at` diskstats and /sys/block fail and only /proc/vmstat answers, as in files
        written by older versions. Before the fix this gave 27000 sectors instead of 9000."""
        rows = []
        for i in range(n):
            denied = [DISKSTATS, SYSBLOCK] if i in at else []
            rows.append(self.sample(300 * i, uptime=1000 + 300 * i, sectors=1_000_000 + 1000 * i, denied=denied,
                                    pgpgout_kb=pgpgout_kb + 1500 * i))
        return rows

    def test_alternating_sources_pgpgout_at_samples_2_and_8_is_not_added_to_the_disks(self):
        rows = self.alternating(pgpgout_kb=5_000_000)  # 10 million sectors: above the threshold of the "born later" disk
        self.assertEqual(rows[2]["sectors_per_disk"], {"pgpgout": 10_006_000})  # the old file, as it was
        r = measure.summarize(rows)
        self.assertEqual(r["flash_writes"]["total_bytes"], 9000 * measure.SECTOR)  # not 27000
        self.assertEqual(r["flash_writes"]["samples_source_changed"], 2)
        self.assertEqual(r["flash_writes"]["source_per_run"], ["disks"])
        self.assertEqual(r["unread_sources"], {"writes": 2})
        self.assertNotIn("vmstat", r["flash_writes"]["note"])  # the note "diskstats and /sys/block denied" was false
        self.assertEqual(r["events"]["phone_reboots"], 0)

    def test_alternating_sources_small_pgpgout_is_not_counted_entirely(self):
        r = measure.summarize(self.alternating(pgpgout_kb=100))  # below 1 GiB: it used to count as a new disk
        self.assertEqual(r["flash_writes"]["total_bytes"], 9000 * measure.SECTOR)

    def test_small_pgpgout_after_a_reboot_is_not_counted(self):
        rows = [self.sample(0, uptime=1000, sectors=1_000_000),
                self.sample(600, uptime=1600, sectors=1_001_000),
                self.sample(1200, uptime=100, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=100),  # rebooted
                self.sample(1800, uptime=700, sectors=5000)]
        r = measure.summarize(rows)
        self.assertEqual(r["events"]["phone_reboots"], 1)
        # 1000 before the reboot, 5000 since the reboot: the 200 pgpgout sectors do not enter
        self.assertEqual(r["flash_writes"]["total_bytes"], 6000 * measure.SECTOR)
        self.assertEqual(r["unread_sources"], {"writes": 1})

    def test_run_entirely_from_pgpgout_stays_counted_with_the_note(self):
        rows = [self.sample(300 * i, uptime=1000 + 300 * i, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=1000 + 500 * i)
                for i in range(4)]
        r = measure.summarize(rows)
        self.assertEqual(r["flash_writes"]["total_bytes"], 1500 * 1024)  # 3 x 500 KiB
        self.assertEqual(r["flash_writes"]["source_per_run"], ["pgpgout"])
        self.assertIn("zram", r["flash_writes"]["note"])
        self.assertEqual(r["unread_sources"], {})

    def record(self, states):
        """One run of `record`, with the phone state changing sample by sample."""
        out = Path(self.dir.name) / "data.jsonl"
        current = [0]
        following = iter(states[1:])

        def sleep(_s):
            current[0] += 10
            with contextlib.suppress(StopIteration):
                self.write(**next(following))

        self.write(**states[0])
        measure.record(self.adb, out, every=10, days=(10 * len(states) - 5) / 86400, process="libbitcoind",
                       now=lambda: current[0], sleep=sleep)
        return [json.loads(x) for x in out.read_text().splitlines()][1:]

    def test_record_fixes_the_disks_and_does_not_fall_back_to_pgpgout(self):
        denied = {"denied": [DISKSTATS, SYSBLOCK], "pgpgout_kb": 5_000_000}
        states = [{"uptime": 1000 + 10 * i, "sectors": 1_000_000 + 1000 * i, **(denied if i in (2, 4) else {})}
                  for i in range(6)]
        rows = self.record(states)
        self.assertEqual(len(rows), 6)
        for i in (2, 4):
            self.assertIsNone(rows[i]["sectors_per_disk"])
            self.assertIn("in this run the source is the disks", rows[i]["errors"]["writes"])
        self.assertTrue(all("pgpgout" not in (r["sectors_per_disk"] or {}) for r in rows))
        r = measure.summarize(rows)
        self.assertEqual(r["flash_writes"]["total_bytes"], 5000 * measure.SECTOR)
        self.assertEqual(r["unread_sources"], {"writes": 2})

    def test_record_does_not_fix_pgpgout_on_a_transient_first_sample(self):
        """diskstats and /sys/block empty only in the first sample: before, pgpgout stayed for the whole run."""
        states = [{"uptime": 1000 + 10 * i, "sectors": 1_000_000 + 1000 * i, "pgpgout_kb": 1000 + 100 * i,
                   **({"denied": [DISKSTATS, SYSBLOCK]} if i < 1 else {})} for i in range(6)]
        rows = self.record(states)
        self.assertIsNone(rows[0]["sectors_per_disk"])
        self.assertIn("before falling back to pgpgout", rows[0]["errors"]["writes"])
        for r in rows[1:]:
            self.assertNotIn("pgpgout", r["sectors_per_disk"])
        r = measure.summarize(rows)
        self.assertEqual(r["flash_writes"]["source_per_run"], ["disks"])
        self.assertEqual(r["flash_writes"]["total_bytes"], 4000 * measure.SECTOR)
        self.assertEqual(r["unread_sources"], {"writes": 1})

    def test_record_fixes_pgpgout_after_three_samples_in_a_row_without_disks(self):
        states = [{"uptime": 1000 + 10 * i, "denied": [DISKSTATS, SYSBLOCK], "pgpgout_kb": 1000 + 100 * i}
                  for i in range(5)]
        rows = self.record(states)
        self.assertEqual([r["sectors_per_disk"] for r in rows],
                         [None, None] + [{"pgpgout": 2000 + 200 * i} for i in (2, 3, 4)])
        r = measure.summarize(rows)
        self.assertEqual(r["flash_writes"]["source_per_run"], ["pgpgout"])
        self.assertEqual(r["flash_writes"]["total_bytes"], 400 * measure.SECTOR)

    def test_record_pgpgout_fixed_that_later_fails_is_an_error_of_the_writes(self):
        states = [{"uptime": 1000 + 10 * i, "denied": [DISKSTATS, SYSBLOCK], "pgpgout_kb": 1000} for i in range(3)]
        states.append({"uptime": 1030, "denied": [DISKSTATS, SYSBLOCK, "cat /proc/vmstat"]})
        rows = self.record(states)
        self.assertIsNone(rows[3]["sectors_per_disk"])
        self.assertIn("in this run the source is /proc/vmstat", rows[3]["errors"]["writes"])

    def test_check_says_with_a_note_when_the_source_is_pgpgout(self):
        self.write(props=PHONE_PROPS, denied=[DISKSTATS, SYSBLOCK], pgpgout_kb=1000)
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            code = measure.main(["check", "--adb", " ".join(FAKE)])
        self.assertEqual(code, 0)
        self.assertIn("NOTE flash writes", output.getvalue())
        self.assertIn("pgpgout", output.getvalue())

    def test_check_with_diskstats_has_no_note_about_pgpgout(self):
        self.write(props=PHONE_PROPS, pgpgout_kb=1000)
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            measure.main(["check", "--adb", " ".join(FAKE)])
        self.assertNotIn("pgpgout", output.getvalue())


PHONE_PROPS = {"ro.build.version.sdk": "28", "ro.build.version.release": "9",
               "ro.product.cpu.abilist": "arm64-v8a,armeabi-v7a", "ro.product.manufacturer": "OnePlus",
               "ro.product.model": "ONEPLUS A6003"}


class TestCheck(Base):
    """The one-minute test before the measurement (docs/MEASURING.md)."""

    def run_check(self, **changes):
        self.write(**{"props": PHONE_PROPS, **changes})
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            code = measure.main(["check", "--adb", " ".join(FAKE)])
        return code, output.getvalue()

    def test_check_phone_ready(self):
        code, text = self.run_check()
        self.assertEqual(code, 0, text)
        self.assertIn("READY to measure", text)
        self.assertIn("node running: pid 4242", text)

    def test_check_android_8_refused(self):
        code, text = self.run_check(props={**PHONE_PROPS, "ro.build.version.sdk": "27"})
        self.assertEqual(code, 1)
        self.assertIn("Android too old", text)

    def test_check_32_bit_phone_refused(self):
        code, text = self.run_check(props={**PHONE_PROPS, "ro.product.cpu.abilist": "armeabi-v7a,armeabi"})
        self.assertEqual(code, 1)
        self.assertIn("not ARM64", text)

    def test_check_node_off(self):
        code, text = self.run_check(process=None)
        self.assertEqual(code, 1)
        self.assertIn("the node is not running", text)

    def test_check_writes_denied_by_permissions(self):
        code, text = self.run_check(denied=[DISKSTATS, SYSBLOCK])
        self.assertEqual(code, 1)
        self.assertIn("NO   flash writes: cannot be read", text)

    def test_check_warns_about_the_usb_cable(self):
        code, text = self.run_check(plugged=True, usb=True)
        self.assertEqual(code, 0)
        self.assertIn("adb over Wi-Fi", text)

    def test_check_adb_missing_or_phone_disconnected(self):
        self.write(mode="no_phone")
        with contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(measure.main(["check", "--adb", " ".join(FAKE)]), 2)
        self.assertIn("error", err.getvalue())
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(measure.main(["check", "--adb", "/does/not/exist"]), 2)


if __name__ == "__main__":
    unittest.main()
