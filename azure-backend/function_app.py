"""Function-scoped authentication is enforced by the Azure Functions host."""
import json
import os
import re
import uuid
from functools import lru_cache

import azure.functions as func
from azure.core.exceptions import ResourceExistsError, ResourceNotFoundError, AzureError
from azure.identity import DefaultAzureCredential
from azure.storage.blob import BlobServiceClient, ContentSettings

from event_payload import InvalidEvent, validate
from event_names import readable_name, index_name, valid_event_id

app = func.FunctionApp(http_auth_level=func.AuthLevel.FUNCTION)


@lru_cache(maxsize=1)
def container():
    return BlobServiceClient(os.environ["EVENT_STORAGE_URL"],
                             credential=DefaultAzureCredential()).get_container_client("events")


def response(body, code=200):
    return func.HttpResponse(json.dumps(body), status_code=code, mimetype="application/json",
                             headers={"Cache-Control": "no-store"})


@app.route(route="ingest", methods=["POST"])
def ingest(req: func.HttpRequest) -> func.HttpResponse:
    raw = req.get_body()
    if len(raw) > 65536:
        return response({"error": "Request too large"}, 413)
    try:
        legacy, payload, digest = validate(raw, req.headers.get("X-Gateway-Id", ""))
        name = readable_name(payload, legacy)
    except InvalidEvent:
        return response({"error": "Invalid event"}, 400)
    try:
        client = container()
        # Preserve old immutable files and accept retries without copying them.
        try:
            old = client.get_blob_client(legacy).get_blob_properties()
        except ResourceNotFoundError:
            old = None
        if old is not None:
            if old.metadata.get("sha256") == digest:
                return response({"stored": True, "duplicate": True})
            return response({"error": "Identity conflict"}, 409)

        # Reserve the full identity atomically before storing the display file.
        # A failed upload can resume from this reservation on the next retry.
        index = client.get_blob_client(index_name(legacy))
        try:
            index.upload_blob(b"", overwrite=False, metadata={"sha256": digest, "event_name": name})
        except ResourceExistsError:
            reserved = index.get_blob_properties().metadata
            if reserved.get("sha256") != digest:
                return response({"error": "Identity conflict"}, 409)
            name = reserved["event_name"]
        blob = client.get_blob_client(name)
        try:
            blob.upload_blob(payload, overwrite=False, metadata={"sha256": digest},
                             content_settings=ContentSettings(content_type="application/json"))
            return response({"stored": True}, 201)
        except ResourceExistsError:
            if blob.get_blob_properties().metadata.get("sha256") == digest:
                return response({"stored": True, "duplicate": True})
            return response({"error": "Identity conflict"}, 409)
    except (AzureError, KeyError):
        return response({"error": "Storage unavailable"}, 503)


# Give laptops a separate function-scoped key for this read-only endpoint.
# The ingest key must not authorize reading. Do not use host/master keys.
@app.route(route="events", methods=["GET"])
def events(req: func.HttpRequest) -> func.HttpResponse:
    try:
        gateway = str(uuid.UUID(req.params.get("gateway", "")))
    except (ValueError, AttributeError):
        return response({"error": "Invalid gateway"}, 400)
    event = req.params.get("id")
    if event is not None and not valid_event_id(event):
        return response({"error": "Invalid id"}, 400)
    try:
        if event:
            name = f"{gateway}/{event}.json"
            try:
                content = container().get_blob_client(name).download_blob().readall()
            except ResourceNotFoundError:
                if not re.fullmatch(r"[0-9a-f]{64}", event):
                    raise
                # Older API clients may still address the full identity hash.
                name = container().get_blob_client(index_name(name)).get_blob_properties().metadata["event_name"]
                content = container().get_blob_client(name).download_blob().readall()
            return func.HttpResponse(content, mimetype="application/json", headers={"Cache-Control": "no-store"})
        # Opaque continuation tokens allow bounded reads even for large histories.
        pages = container().list_blobs(name_starts_with=gateway + "/", results_per_page=100).by_page(
            continuation_token=req.params.get("cursor"))
        page = next(pages, [])
        items = [{"id": b.name.rsplit("/", 1)[1][:-5], "uploadedAt": b.last_modified.isoformat()}
                 for b in page]
        return response({"events": items, "cursor": pages.continuation_token})
    except ResourceNotFoundError:
        return response({"error": "Not found"}, 404)
    except (AzureError, KeyError, ValueError):
        return response({"error": "Storage unavailable"}, 503)
