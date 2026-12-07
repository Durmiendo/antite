"""Leave address editing on a new tab by tapping outside or pressing Back, then open a tile.

Usage: python3 -I tools/e2e/ntp_tile.py --serial HOST:PORT

Needs a browser with an engine; the tile comes from history, so example.com is visited first.
"""
import argparse
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from device import Device  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", required=True)
    ap.add_argument("--out", default="build/e2e")
    a = ap.parse_args()
    d = Device(a.serial, a.out)
    d.stop()
    d.launch("https://example.com/")
    d.wait("Меню", timeout=30, exact=True)
    time.sleep(3)

    print("1. Tapping outside the address field on a new tab leaves editing")
    d.tap("Новая вкладка")
    d.wait("Введите запрос или URL", exact=True)
    _, y = d.center(d.wait("Закреплённые", exact=True))
    d.shell(f"input tap 10 {y}")
    d.wait("Меню", timeout=6, exact=True)

    print("2. Back on a new tab leaves address editing")
    d.tap("Новая вкладка")
    time.sleep(2)
    d.shell("input keyevent BACK")
    time.sleep(2)
    if d.find("Меню", exact=True) is None:
        d.fail("toolbar stayed in address editing after Back")

    print("3. Tapping the empty area below suggestions leaves editing")
    d.tap("Новая вкладка")
    d.wait("Введите запрос или URL", exact=True)
    d.type("focustest.invalid")
    d.wait("Перейти", exact=True)
    height = int(d.shell("wm size").split()[-1].split("x")[1])
    d.shell(f"input tap 10 {height * 45 // 100}")
    d.wait("Меню", timeout=6, exact=True)

    print("4. A tile opens the site even when the address field starts focused")
    d.tap("Новая вкладка")
    d.wait("Введите запрос или URL", exact=True)
    d.tap("example.com", exact=True)
    d.wait("Меню", timeout=10, exact=True)
    time.sleep(3)
    if d.find("Введите запрос или URL") is not None:
        d.fail("toolbar still shows the address placeholder")
    d.wait("example.com")
    print("OK")


if __name__ == "__main__":
    main()
