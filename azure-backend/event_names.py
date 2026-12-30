"""Display names are separate from immutable device/boot/event identities."""
import json
import re
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from event_payload import InvalidEvent

LEGACY_ID = r"[0-9a-f]{64}"
READABLE_ID = r"[0-9]{4}-[0-9]{2}-[0-9]{2}_[0-9]{2}-[0-9]{2}-[0-9]{2}_ID[1-9][0-9]{0,9}_[0-9a-f]{8}"


def valid_event_id(value):
    return isinstance(value, str) and re.fullmatch(f"(?:{LEGACY_ID}|{READABLE_ID})", value) is not None


def readable_name(payload, legacy_name):
    data = json.loads(payload)
    try:
        instant = datetime(1970, 1, 1, tzinfo=timezone.utc) + timedelta(milliseconds=data["receivedAtMs"])
        stamp = instant.astimezone(ZoneInfo("Europe/Warsaw"))
    except (ValueError, OverflowError) as exc:
        raise InvalidEvent("Unrepresentable receivedAtMs") from exc
    gateway, identity = legacy_name.split("/")
    timestamp = f"{stamp.year:04d}-{stamp.month:02d}-{stamp.day:02d}_{stamp.hour:02d}-{stamp.minute:02d}-{stamp.second:02d}"
    return f"{gateway}/{timestamp}_ID{data['eventId']}_{identity[:8]}.json"


def index_name(legacy_name):
    return "_event_index/" + legacy_name.removesuffix(".json")
