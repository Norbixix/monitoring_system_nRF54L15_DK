"""Extract a downloaded event without Azure credentials or network access."""
import argparse
import base64
import csv
import io
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont
from distance_format import centimetres


def font(size):
    for name in ("C:/Windows/Fonts/arial.ttf", "DejaVuSans.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default()


def export(source, output):
    data = json.loads(source.read_text(encoding="utf-8-sig"))
    values = data.get("distancesMm")
    if not isinstance(values, list) or len(values) != 64 or not all(
        type(v) is int and -32768 <= v <= 32767 for v in values
    ):
        raise ValueError("Expected 64 signed integer distances in millimetres")
    jpeg = base64.b64decode(data["jpegBase64"], validate=True)
    with Image.open(io.BytesIO(jpeg)) as photo:
        if photo.format != "JPEG" or not (1 <= photo.width <= 320 and 1 <= photo.height <= 320):
            raise ValueError("Unexpected JPEG format or dimensions")
        photo.load()
        dimensions = photo.size
    event_id = int(data["eventId"])
    output.mkdir(parents=True, exist_ok=True)
    stem = f"event-{event_id}"
    paths = [output / (stem + suffix) for suffix in (".jpg", "-map-cm.csv", "-map.png")]
    if any(p.exists() for p in paths):
        raise FileExistsError("Export already exists; choose a different --output directory")
    paths[0].write_bytes(jpeg)
    with paths[1].open("w", newline="", encoding="utf-8") as stream:
        writer = csv.writer(stream)
        writer.writerows([[centimetres(v) for v in values[i:i+8]] for i in range(0, 64, 8)])

    # Keep the firmware's row order, without rotation, mirroring or filtering.
    canvas = Image.new("RGB", (940, 1030), "white")
    draw = ImageDraw.Draw(canvas)
    draw.text((55, 25), f"VL53L5CX | event #{event_id} | PIR {data['pir']} | cm", fill="#182328", font=font(30))
    draw.text((55, 75), "Whole cm / no status filtering / original row order", fill="#45545a", font=font(20))
    minimum, maximum = min(values), max(values)

    def color(value):
        t = (value - minimum) / max(1, maximum - minimum)
        a, b = (224, 243, 241), (17, 85, 120)
        return tuple(round(x + (y-x)*t) for x, y in zip(a, b))

    left, top, cell = 80, 155, 100
    for index in range(8):
        draw.text((left + index*cell + 50, top - 25), str(index+1), anchor="mm", fill="#45545a", font=font(21))
        draw.text((left - 25, top + index*cell + 50), str(index+1), anchor="mm", fill="#45545a", font=font(21))
    for index, value in enumerate(values):
        x, y = left + (index % 8)*cell, top + (index // 8)*cell
        rgb = color(value)
        draw.rectangle((x, y, x+cell, y+cell), fill=rgb, outline="white", width=2)
        ink = "white" if sum(rgb) < 400 else "#17272e"
        draw.text((x+50, y+50), centimetres(value), anchor="mm", fill=ink, font=font(25))
    draw.text((80, 980), f"Color scale for this frame: {centimetres(minimum)} to {centimetres(maximum)} cm", fill="#45545a", font=font(21))
    canvas.save(paths[2])
    print(f"Event {event_id}; PIR={data['pir']}; JPEG={dimensions}, {len(jpeg)} bytes; cells={len(values)}")
    for path in paths:
        print(path.resolve())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    export(args.source, args.output)
