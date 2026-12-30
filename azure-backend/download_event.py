"""Download an event over HTTPS; prompt for the read key without echoing it."""
import argparse
import base64
import getpass
import json
from pathlib import Path
from urllib.parse import urlencode, urlparse
from urllib.request import Request, build_opener, HTTPRedirectHandler
from distance_format import centimetres


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("endpoint", help="https://APP.azurewebsites.net/api/events")
    parser.add_argument("gateway", help="Gateway UUID from the events container folder")
    parser.add_argument("--id", help="Event ID returned by the listing (filename without .json; legacy hashes also supported)")
    parser.add_argument("--cursor", help="Next-page cursor returned by the listing")
    parser.add_argument("--output", default="downloads")
    args = parser.parse_args()
    url = urlparse(args.endpoint)
    if (url.scheme != "https" or not (url.hostname or "").endswith(".azurewebsites.net")
            or url.path != "/api/events" or url.query or url.fragment or url.username or url.port):
        parser.error("Use the Azure HTTPS /api/events endpoint without a key or query")
    params = {"gateway": args.gateway}
    if args.id:
        params["id"] = args.id
    if args.cursor:
        params["cursor"] = args.cursor
    request = Request(args.endpoint + "?" + urlencode(params),
                      headers={"x-functions-key": getpass.getpass("Read-only events function key: ")})
    with build_opener(NoRedirect()).open(request, timeout=30) as response:
        data = json.load(response)
    if not args.id:
        print(json.dumps(data, indent=2))
        return
    target = Path(args.output)
    target.mkdir(parents=True, exist_ok=True)
    name = f'event-{int(data["eventId"])}-{int(data["receivedAtMs"])}'
    (target / (name + ".json")).write_text(json.dumps(data, indent=2), encoding="utf-8")
    if data.get("jpegBase64"):
        (target / (name + ".jpg")).write_bytes(base64.b64decode(data["jpegBase64"], validate=True))
    distances = data.get("distancesMm")
    if distances:
        rows = [",".join(centimetres(v) for v in distances[i:i+8]) for i in range(0, 64, 8)]
        (target / (name + "-cm.csv")).write_text("\n".join(rows), encoding="utf-8")
    print(f"Downloaded to {target.resolve()}")


if __name__ == "__main__":
    main()
