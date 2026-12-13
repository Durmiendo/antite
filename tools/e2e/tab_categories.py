"""Tab categories: new tabs follow the open page, dragging changes categories, swipes change pages, and counts follow.
"Несортированные" holds uncategorized tabs and "Все" is optional. Deleting a category keeps its tabs, and locking
incognito hides its tabs.

Usage: python3 -I tools/e2e/tab_categories.py --serial SERIAL

Opens example.com in the category for its frequent sites. Needs no incognito tabs. Latin names only: adb input text
cannot type Cyrillic. Leaves the per-category count off and no category or pin behind.
"""
import argparse
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from device import Device  # noqa: E402
from nav import chip_count, long_press, open_switcher, open_tabs_settings, set_each_count, to_browser  # noqa: E402

NAME = "Work"
UNSORTED = "Несортированные"
SHOW_ALL = "Показывать вкладку «Все»"


def back(d, times):
    for _ in range(times):
        d.shell("input keyevent BACK")
        time.sleep(1)




def delete_categories(d):
    """Deletes every category named NAME; returns whether there was one."""
    open_tabs_settings(d)
    d.scroll_to("Мои категории")
    d.tap("Мои категории", exact=True)
    time.sleep(1)
    found = False
    while d.find(NAME, exact=True) is not None:
        found = True
        d.tap(NAME, exact=True)
        time.sleep(1)
        d.scroll_to("Удалить категорию")
        # scroll_to stops at a row just above the screen edge, where a tap would hit the navigation bar.
        d.shell("input swipe 540 1600 540 900 250")
        time.sleep(0.6)
        d.tap("Удалить категорию", exact=True)
        d.tap("Удалить", exact=True)
        time.sleep(1.5)
    to_browser(d)
    return found




def set_incognito_lock(d):
    open_tabs_settings(d)
    d.scroll_to("Инкогнито")
    d.tap("Инкогнито", exact=True)
    d.tap("Вход по разблокировке", exact=True)
    to_browser(d)


def drag_card_to_chip(d, chip):
    """Long press on the first card of the open page, then drag it onto a strip chip."""
    close = [n for n in d.nodes() if n.get("content-desc") == "Закрыть вкладку"]
    if not close:
        d.fail("no tab card on this page")
    x1, y1, x2, y2 = d.bounds(close[0])
    sx, sy = x1 - 150, y2 + 200
    tx, ty = d.center(d.wait(chip, exact=True))
    steps = "; ".join(f"input motionevent MOVE {sx + (tx - sx) * i // 8} {sy + (ty - sy) * i // 8}" for i in range(1, 9))
    d.shell(f"input motionevent DOWN {sx} {sy}; sleep 1; {steps}; sleep 0.5; input motionevent UP {tx} {ty}")
    time.sleep(1.5)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", required=True)
    ap.add_argument("--out", default="build/e2e")
    a = ap.parse_args()
    d = Device(a.serial, a.out)
    d.stop()
    d.launch()
    d.wait("Меню", timeout=60, exact=True)
    time.sleep(3)

    delete_categories(d)
    print("1. a category made in settings, with counts on each category")
    set_each_count(d, True)
    open_tabs_settings(d)
    d.scroll_to("Мои категории")
    d.tap("Мои категории", exact=True)
    d.tap("Добавить категорию", exact=True)
    d.type(NAME)
    d.tap("Сохранить", exact=True)
    d.wait("Цвет", exact=True)
    to_browser(d)

    print("2. the strip shows it; a new tab from the switcher lands in it")
    open_switcher(d)
    for chip in (UNSORTED, NAME, "Инкогнито"):
        d.wait(chip, exact=True)
    if d.find("Все", exact=True) is not None:
        d.fail("the All page is visible by default")
    d.tap(NAME, exact=True)
    time.sleep(1)
    d.wait("Здесь пока нет вкладок", exact=True)
    if chip_count(d, NAME) != 0:
        d.fail(f"count of an empty category: {chip_count(d, NAME)}")
    plus = [n for n in d.nodes() if n.get("content-desc") == "Новая вкладка"]
    x, y = d.center(plus[0])
    d.shell(f"input tap {x} {y}")
    time.sleep(2)
    d.shell("input keyevent BACK")
    time.sleep(1)
    open_switcher(d)
    if d.find("Здесь пока нет вкладок", exact=True) is not None:
        d.fail("the switcher did not open on the new tab's category")
    if chip_count(d, NAME) != 1:
        d.fail(f"category count after a new tab: {chip_count(d, NAME)}")

    print("2a. dragging a card into a category and back into Unsorted updates both counts")
    d.tap(UNSORTED, exact=True)
    time.sleep(1)
    unsorted = chip_count(d, UNSORTED)
    if unsorted is None or unsorted < 1:
        d.fail("the Unsorted page has no tabs to move")
    drag_card_to_chip(d, NAME)
    if (chip_count(d, NAME), chip_count(d, UNSORTED)) != (2, unsorted - 1):
        d.fail("counts after dragging a card into the category")
    d.tap(NAME, exact=True)
    time.sleep(1)
    drag_card_to_chip(d, UNSORTED)
    if (chip_count(d, NAME), chip_count(d, UNSORTED)) != (1, unsorted):
        d.fail("counts after dragging a card back into Unsorted")

    print("3. a swipe goes to the next category (incognito, empty)")
    d.shell("input swipe 900 1500 150 1500 250")
    time.sleep(1.5)
    d.wait("Здесь пока нет вкладок", exact=True)
    d.shell("input swipe 150 1500 900 1500 250")
    time.sleep(1.5)
    if d.find("Здесь пока нет вкладок", exact=True) is not None:
        d.fail("swiping back did not return to the category")
    d.shell("input keyevent BACK")
    time.sleep(1)

    print("3a. All appears when enabled and includes the categorized tab")
    open_tabs_settings(d)
    d.scroll_to(SHOW_ALL)
    d.tap(SHOW_ALL, exact=True)
    to_browser(d)
    open_switcher(d)
    check_all_and_disable(d, unsorted)
    check_category_actions(d)
    print("OK")


def check_all_and_disable(d, unsorted):
    d.tap("Все", exact=True)
    all_count = chip_count(d, "Все")
    if all_count != unsorted + 1:
        d.fail(f"All has {all_count} tabs, expected {unsorted} uncategorized and 1 categorized")
    to_browser(d)
    open_tabs_settings(d)
    d.scroll_to(SHOW_ALL)
    d.tap(SHOW_ALL, exact=True)
    to_browser(d)
    open_switcher(d)
    d.wait(UNSORTED, exact=True)
    if d.find("Все", exact=True) is not None:
        d.fail("the All page is still visible after disabling it")
    to_browser(d)


def check_category_actions(d):
    print("4. a pin tied to the category opens there")
    # Frequent sites come from the history of the tab's category: the new one has none until a page is opened in it.
    d.tap("Меню", exact=True)
    d.tap("Новая вкладка", exact=True)
    time.sleep(2)
    d.tap("Введите запрос или URL", exact=True)
    time.sleep(1)
    d.type("https://example.com/")
    d.shell("input keyevent 66")
    time.sleep(4)
    d.tap("Меню", exact=True)
    d.tap("Новая вкладка", exact=True)
    time.sleep(2)
    d.wait("Часто посещаемые", exact=True)
    long_press(d, "example.com")
    d.tap("Закрепить", exact=True)
    time.sleep(1.5)
    long_press(d, "example.com")
    d.tap("Категория: Несортированные", exact=True)
    d.tap(NAME, exact=True)
    time.sleep(1.5)
    frequent = d.wait("Часто посещаемые", exact=True)
    if any(n.get("text") == "example.com" and d.bounds(n)[1] < d.bounds(frequent)[1] for n in d.nodes()):
        d.fail("a categorized pin is visible on the uncategorized page")
    d.shell("input swipe 900 700 150 700 250")
    d.wait(NAME, exact=True)
    d.tap("example.com", exact=True)
    time.sleep(3)
    open_switcher(d)
    if chip_count(d, NAME) != 2:
        d.fail(f"category count after opening the pin: {chip_count(d, NAME)}")
    d.shell("input keyevent BACK")
    time.sleep(1)

    print("5. deleting the category keeps its tabs in Unsorted")
    d.tap("Меню", exact=True)
    d.tap("Новая вкладка", exact=True)
    time.sleep(2)
    d.shell("input swipe 900 700 150 700 250")
    d.wait(NAME, exact=True)
    long_press(d, "example.com")
    d.tap("Открепить", exact=True)
    time.sleep(1)
    if not delete_categories(d):
        d.fail("the category is gone from settings")
    set_each_count(d, False)
    open_switcher(d)
    if d.find(NAME, exact=True) is not None:
        d.fail("the deleted category is still in the strip")
    d.wait(UNSORTED, exact=True)
    d.shell("input keyevent BACK")
    time.sleep(1)

    print("6. with unlock to enter, incognito shows the lock (Waydroid has no screen lock, so it stays locked)")
    set_incognito_lock(d)
    open_switcher(d)
    d.tap("Инкогнито", exact=True)
    d.wait("Вкладки инкогнито заблокированы", exact=True)
    d.shell("input keyevent BACK")
    time.sleep(1)
    set_incognito_lock(d)
    open_switcher(d)
    d.tap("Инкогнито", exact=True)
    d.wait("Здесь пока нет вкладок", exact=True)
    d.shell("input keyevent BACK")


if __name__ == "__main__":
    main()
