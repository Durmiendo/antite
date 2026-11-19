"""With a password on the key ring the tabs are under it: on entry the browser shows what "При входе" says - the
password (default), the last tab outside locked categories, or a new tab in "Все".

Usage: python3 -I tools/e2e/locked_start.py --serial HOST:PORT --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

Leaves the device key and the default entry behind.
"""
import argparse
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from device import PACKAGE, Device  # noqa: E402
from nav import to_browser  # noqa: E402
from prefs import no_tabs, set_prefs  # noqa: E402
from server import ReportServer  # noqa: E402
from vault import PASSWORD, open_keys, password_dialog, pick, reset  # noqa: E402

PORT = 8783
MARK = f"kept{int(time.time()) % 100000}"
PAGE = f"<!doctype html><meta name=viewport content='width=device-width'><title>{MARK}</title><h1>{MARK}</h1>".encode()


def come_back(d):
    d.shell("input keyevent HOME")
    time.sleep(2)
    d.shell(f"am start -n {PACKAGE}/.MainActivity")
    time.sleep(3)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", required=True)
    ap.add_argument("--out", default="build/e2e")
    ap.add_argument("--test-apk", required=True)
    a = ap.parse_args()
    d = Device(a.serial, a.out)
    d.install(a.test_apk)
    server = ReportServer(PORT, {"/kept": PAGE})
    server.attach(d)
    no_tabs(d)
    set_prefs(d, {"lockedStart": None})
    d.launch(f"http://localhost:{PORT}/kept")
    d.wait(MARK, timeout=60, exact=True)
    time.sleep(2)
    try:
        print("1. the key goes to a password")
        open_keys(d)
        pick(d, "Ключ", "Пароль")
        password_dialog(d, PASSWORD, twice=True)
        d.wait("без гарантии стирания", timeout=30)
        to_browser(d)

        print("2. by default the password is asked on entry, then the tabs come")
        come_back(d)
        d.wait("Пароль Antite", timeout=15)
        if d.find(MARK, exact=True) is not None:
            d.fail("the tab is shown before the password")
        password_dialog(d, PASSWORD)
        d.wait(MARK, timeout=30, exact=True)

        print("3. \"Последняя вкладка\": the last tab without the password")
        open_keys(d)
        d.scroll_to("При входе")
        pick(d, "При входе", "Последняя вкладка")
        to_browser(d)
        come_back(d)
        if d.find("Пароль Antite") is not None:
            d.fail("the password is asked with the last tab chosen")
        d.wait(MARK, timeout=30, exact=True)

        print("4. \"Новая вкладка во «Все»\": a new tab, the old one not shown")
        open_keys(d)
        d.scroll_to("При входе")
        pick(d, "При входе", "Новая вкладка во «Все»")
        to_browser(d)
        come_back(d)
        if d.find("Пароль Antite") is not None or d.find(MARK, exact=True) is not None:
            d.fail("not a new tab on entry")
    finally:
        print("5. back to the device key")
        d.shell("input keyevent 4")
        time.sleep(1)
        reset(d)
        set_prefs(d, {"lockedStart": None})
    print("OK")


if __name__ == "__main__":
    main()
