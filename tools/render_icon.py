from copy import deepcopy
from io import BytesIO
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

from PIL import Image, ImageChops


ROOT = Path(__file__).resolve().parents[1]
DESTINATION = ROOT / "app/src/main/res/drawable-nodpi"
SVG_NS = "http://www.w3.org/2000/svg"


def render(svg, size):
    png = subprocess.run(
        ["rsvg-convert", "--width", str(size), "--height", str(size)],
        input=svg, stdout=subprocess.PIPE, check=True,
    ).stdout
    return Image.open(BytesIO(png)).convert("RGBA")


def layer(source, *, background, artwork, piece=None):
    svg = deepcopy(source)
    for element in list(svg):
        if (element.get("id") == "graphite-background" and not background
                or element.get("id") == "icon-balanced" and not artwork):
            svg.remove(element)
    if artwork:
        svg.set("viewBox", "-252 -252 1752 1752")
    if piece:
        group = svg.find("./{*}g[@id='icon-balanced']")
        if group is None or group.find(f"./*[@id='{piece}']") is None:
            raise ValueError(f"missing icon layer {piece}")
        for element in list(group):
            if element.get("id") != piece:
                group.remove(element)
    return ET.tostring(svg, encoding="utf-8")


def main():
    ET.register_namespace("", SVG_NS)
    source = (ROOT / "icon2.svg").read_bytes()
    svg = ET.fromstring(source)
    expected = {"graphite-background", "icon-balanced"}
    if not expected.issubset({element.get("id") for element in svg}):
        raise ValueError("icon2.svg is missing the background or artwork layer")

    DESTINATION.mkdir(parents=True, exist_ok=True)
    render(source, 256).convert("RGB").save(DESTINATION / "antite_icon.png", optimize=True)
    size = 432
    render(layer(svg, background=True, artwork=False), size).convert("RGB").save(
        DESTINATION / "antite_icon_background.png", optimize=True,
    )
    foreground = render(layer(svg, background=False, artwork=True), size)
    foreground.save(DESTINATION / "antite_icon_foreground.png", optimize=True)
    triangle = render(layer(svg, background=False, artwork=True, piece="triangle"), size).getchannel("A")
    ribbon = render(layer(svg, background=False, artwork=True, piece="front-ribbon"), size).getchannel("A")
    cutout = ImageChops.multiply(triangle, ImageChops.invert(ribbon))
    monochrome = Image.new("RGBA", foreground.size, "white")
    monochrome.putalpha(ImageChops.subtract(foreground.getchannel("A"), cutout))
    monochrome.save(DESTINATION / "antite_icon_monochrome.png", optimize=True)


if __name__ == "__main__":
    main()
