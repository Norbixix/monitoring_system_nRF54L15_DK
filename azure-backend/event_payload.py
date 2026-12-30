"""Validate the Android wire envelope before writing anything to storage."""
import base64
import hashlib
import io
import json
import re
import uuid

from PIL import Image


class InvalidEvent(ValueError):
    pass


def require(condition):
    if not condition:
        raise InvalidEvent("Invalid event")


def integer(value, minimum, maximum):
    return type(value) is int and minimum <= value <= maximum


def validate(raw: bytes, gateway: str):
    require(len(raw) <= 65536)
    try:
        gateway = str(uuid.UUID(gateway))
        data = json.loads(raw)
    except (ValueError, TypeError, AttributeError, UnicodeError) as exc:
        raise InvalidEvent("Invalid envelope") from exc
    require(isinstance(data, dict))
    fields = {"schema", "device", "boot", "eventId", "receivedAtMs", "uptimeMs",
              "pir", "tofState", "cameraState", "tofError", "cameraError",
              "distancesMm", "jpegBase64"}
    require(set(data) == fields)
    require(integer(data["schema"], 1, 1) and integer(data["pir"], 0, 0))
    require(isinstance(data["device"], str) and
            re.fullmatch(r"(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}", data["device"]))
    require(isinstance(data["boot"], str) and re.fullmatch(r"[0-9a-f]{32}", data["boot"]))
    require(integer(data["eventId"], 1, 0xffffffff))
    require(integer(data["receivedAtMs"], 0, 2**63 - 1))
    require(integer(data["uptimeMs"], 0, 2**63 - 1))
    for name in ("tofState", "cameraState"):
        require(integer(data[name], 1, 3))
    for name in ("tofError", "cameraError"):
        require(integer(data[name], -32768, 32767))
    distances = data["distancesMm"]
    if distances is not None:
        require(isinstance(distances, list) and len(distances) == 64)
        require(all(integer(d, -32768, 32767) for d in distances))
    require(data["tofState"] != 1 or distances is not None)
    encoded = data["jpegBase64"]
    require(data["cameraState"] != 1 or encoded is not None)
    if encoded is not None:
        require(isinstance(encoded, str) and len(encoded) <= 43692)
        try:
            jpeg = base64.b64decode(encoded, validate=True)
            require(4 <= len(jpeg) <= 32768)
            with Image.open(io.BytesIO(jpeg)) as image:
                require(image.format == "JPEG" and 1 <= image.width <= 320 and 1 <= image.height <= 320)
                image.load()
        except (ValueError, OSError, Image.DecompressionBombError) as exc:
            raise InvalidEvent("Invalid JPEG") from exc
    # One immutable blob is the commit record for the entire event. No partial
    # image/map pair is ever visible, even if a client retries after a timeout.
    canonical = json.dumps(data, sort_keys=True, separators=(",", ":")).encode()
    identity = f'{data["device"].upper()}|{data["boot"]}|{data["eventId"]}'
    name = gateway + "/" + hashlib.sha256(identity.encode()).hexdigest() + ".json"
    return name, canonical, hashlib.sha256(canonical).hexdigest()
