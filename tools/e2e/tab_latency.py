"""Time from an ADB launch or tap command to the first recorded frame of the expected tab.

Use the perf APK with an installed engine. Frames and timing markers use different clocks:
frame arrival and command start use the host clock; AntiteTiming spans use the Android clock.
"""
import argparse
from contextlib import contextmanager
import os
import queue
import re
import statistics
import struct
import subprocess
import sys
import threading
import time

from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from device import PACKAGE, Device  # noqa: E402
from nav import open_switcher  # noqa: E402
from server import ReportServer  # noqa: E402

PORT = 8786
RED = (222, 29, 55)
BLUE = (31, 65, 225)
APP = f"{PACKAGE}/.MainActivity"
LAUNCH = f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {APP}"
MARK = re.compile(r"AntiteTiming\(\s*(\d+)\): ([a-z.]+) (\d+)$")


def page(title, color):
    return (f"<!doctype html><meta name=viewport content='width=device-width'><title>{title}</title>"
            f"<body style='margin:0;background:rgb{color};height:300vh;color:white'>{title}").encode()


def matches(image, color):
    w, h = image.size
    points = [image.getpixel((w * x // 5, h * y // 5)) for x in range(1, 5) for y in range(2, 5)]
    return sum(max(abs(p - c) for p, c in zip(point, color)) <= 20 for point in points) >= 11


def recorded_frames(stream, color, seen):
    while raw := stream.read(20):
        if len(raw) != 20:
            return
        _, width, height, stride, _ = struct.unpack("<5I", raw)
        body = stream.read(stride * height)
        if len(body) != stride * height:
            return
        now = time.monotonic_ns()
        img = Image.frombytes("RGB", (width, height), body, "raw", "RGB", stride)
        seen.put((now, matches(img, color)))


def visible(d, command, color):
    seen = queue.Queue()
    rec = subprocess.Popen(
        ["adb", "-s", d.serial, "exec-out", "screenrecord", "--output-format=frames", "--size", "270x600", "-"],
        stdout=subprocess.PIPE,
    )
    reader = threading.Thread(target=recorded_frames, args=(rec.stdout, color, seen), daemon=True)
    reader.start()
    try:
        _, ready = seen.get(timeout=8)
        if ready:
            d.fail("target tab is already visible before the measured input")
        start = time.monotonic_ns()
        result = d.shell(command)
        limit = time.monotonic() + 10
        while time.monotonic() < limit:
            stamp, target = seen.get(timeout=max(0.1, limit - time.monotonic()))
            if stamp >= start and target:
                return (stamp - start) / 1e6, result
        d.fail("target tab did not appear")
    except queue.Empty:
        d.fail("screenrecord stopped before the target tab appeared")
    finally:
        rec.terminate()
        rec.wait(timeout=10)
        reader.join(timeout=2)


@contextmanager
def timing(d):
    points = []
    ready = threading.Event()
    token = f"trial-{time.monotonic_ns()}"
    log = subprocess.Popen(
        ["adb", "-s", d.serial, "logcat", "-T", "1", "-v", "brief", "-s", "AntiteTiming:I"],
        stdout=subprocess.PIPE, text=True,
    )

    def collect():
        for line in log.stdout:
            if line.rstrip().endswith(f": {token}"):
                ready.set()
            elif ready.is_set() and (match := MARK.search(line.rstrip())):
                pid, label, ns = match.groups()
                points.append((int(pid), label, int(ns)))

    reader = threading.Thread(target=collect, daemon=True)
    reader.start()
    try:
        for _ in range(10):
            d.shell(f"log -p i -t AntiteTiming {token}")
            if ready.wait(0.2):
                break
        else:
            d.fail("timing reader did not receive its start marker")
        yield points
    finally:
        log.terminate()
        log.wait(timeout=10)
        reader.join(timeout=2)


def spans(points):
    starts = {}
    totals = {}
    marks = {}
    main = next((pid for pid, label, _ in points if label in ("activity.begin", "resume.begin", "card.live", "card.unloaded")), None)
    for pid, label, ns in points:
        if pid != main:
            if label.startswith("app.locales."):
                label = f"child.locales.{pid}.{label.rsplit('.', 1)[1]}"
            else:
                continue
        if label.endswith(".begin"):
            starts[label[:-6]] = ns
        elif label.endswith(".end") and label[:-4] in starts:
            name = label[:-4]
            span = (ns - starts.pop(name)) / 1e6
            metric = "child.locales" if name.startswith("child.locales.") else name
            totals[metric] = totals.get(metric, 0) + span
        else:
            marks.setdefault(label, ns)
    activity = next((ns for pid, label, ns in points if pid == main and label == "activity.begin"), None)
    start = marks.get("card.live", marks.get("card.unloaded", activity))
    if start is not None and "gecko.paint" in marks:
        totals["gecko.paint"] = (marks["gecko.paint"] - start) / 1e6
    return totals


def choose(d, color, unloaded):
    name = "Timing red" if color == RED else "Timing blue"
    open_switcher(d)
    node = d.find(name, exact=True)
    if node is None:
        d.shell("input swipe 540 500 540 1450 250")
        node = d.wait(name, exact=True)
    x, y = d.center(node)
    result = trial(d, "unloaded" if unloaded else "live", f"input tap {x} {y}", color)
    expected = "card.unloaded" if unloaded else "card.live"
    if not any(label == expected for _, label, _ in result[2]):
        d.fail(f"the selected tab did not have the expected state: {expected}")
    return result


def trial(d, label, command, color):
    with timing(d) as points:
        elapsed, result = visible(d, command, color)
        time.sleep(0.15)
    stages = spans(points)
    total = re.search(r"^TotalTime: (\d+)", result, re.M)
    if total:
        stages["android.displayed"] = int(total[1])
    print(f"{label}: visible={elapsed:.1f} ms  " +
          " ".join(f"{key}={value:.1f}" for key, value in stages.items()), flush=True)
    return elapsed, stages, points


def summary(results):
    for label, samples in results.items():
        if not samples:
            continue
        metrics = {"visible": [ms for ms, _, _ in samples]}
        for _, stages, _ in samples:
            for key, value in stages.items():
                metrics.setdefault(key, []).append(value)
        print(f"{label} median / max in ms")
        for key, values in metrics.items():
            print(f"  {key}: {statistics.median(values):.1f} / {max(values):.1f} (n={len(values)})")


def wait_until(predicate, seconds=10):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if value := predicate():
            return value
        time.sleep(0.02)
    return None


def first(points, label):
    return next((ns for _, name, ns in points if name == label), None)


def back(points):
    return first(points, "back.handled") or first(points, "back")


def cold_stall(d, point):
    d.stop()
    with timing(d) as points:
        command = f"{LAUNCH} --es tabTimingDelay {point}"
        proc = subprocess.Popen(["adb", "-s", d.serial, "shell", command], stdout=subprocess.DEVNULL)
        try:
            start = wait_until(lambda: first(points, f"{point}.begin"))
            if start is None:
                d.fail(f"the {point} delay did not start")
            time.sleep(0.12)
            d.shell("input keyevent BACK")
            end = wait_until(lambda: first(points, f"{point}.end"))
            if end is None or end - start < 1_100_000_000:
                d.fail(f"the {point} delay was not applied")
            wait_until(lambda: back(points), 1)
        finally:
            proc.wait(timeout=15)
    handled = f"{(back(points) - start) / 1e6:.1f} ms after the delay began" if back(points) else "not delivered to the activity"
    print(f"stall {point}: {(end - start) / 1e6:.1f} ms, Back {handled}")


def gecko_stall(d, server):
    d.launch(f"http://localhost:{PORT}/blue")
    d.wait("Меню", exact=True)
    with timing(d) as points:
        d.launch(f"http://localhost:{PORT}/slow")
        if not wait_until(lambda: "/slow" in server.requests):
            d.fail("Gecko did not request the slow page")
        d.shell("input keyevent BACK")
        if not wait_until(lambda: back(points), 0.9):
            d.fail("Back was not handled while the local server was delaying the page")
    print("stall gecko: Back handled while the server delayed the page for 1.2 s")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", default="build/e2e/tab-latency")
    parser.add_argument("--times", type=int, default=5)
    parser.add_argument("--stalls", action="store_true")
    parser.add_argument("--reuse-tabs", action="store_true")
    args = parser.parse_args()
    d = Device(args.serial, args.out)
    server = ReportServer(PORT, {
        "/red": page("Timing red", RED),
        "/blue": page("Timing blue", BLUE),
        "/slow": page("Timing slow", RED),
    }, delays={"/slow": 1.2})
    server.attach(d)
    results = {label: [] for label in ("cold", "warm", "unloaded", "live")}
    try:
        if args.reuse_tabs:
            d.shell(LAUNCH)
            d.wait("Меню", exact=True)
        else:
            d.launch(f"http://localhost:{PORT}/red")
            d.wait("Меню", exact=True)
            time.sleep(2)
            d.launch(f"http://localhost:{PORT}/blue")
        time.sleep(4)
        for i in range(args.times):
            d.stop()
            time.sleep(0.7)
            results["cold"].append(trial(d, "cold", LAUNCH, BLUE))
            time.sleep(2.2)
            d.shell("input keyevent HOME")
            time.sleep(0.7)
            results["warm"].append(trial(d, "warm", LAUNCH, BLUE))
            results["unloaded"].append(choose(d, RED, unloaded=True))
            results["live"].append(choose(d, BLUE, unloaded=False))
            time.sleep(2.2)
        summary(results)
        if args.stalls:
            cold_stall(d, "disk")
            cold_stall(d, "keystore")
            gecko_stall(d, server)
    finally:
        server.close()


if __name__ == "__main__":
    main()
