#!/usr/bin/env python3
"""Fault proxy for the Internxt Drive API (issue #22 live checks).

Listens on 127.0.0.1 and forwards every request to https://gateway.internxt.com
with the same method, path, query, headers and body, and returns the upstream
status, headers and body. A rules file (re-read on every request) injects
faults; the engine points at this proxy through the INTERNXT_API_URL seam.

Rules file, one rule per line, longest matching prefix wins, `#` comments:
  5xx <path-prefix>       answer the given 500/502/503/504/... status with a
                          short JSON body, do not forward
  delay <ms> <path-prefix>  sleep before forwarding
  cut                     accept the connection and close it without a response

Request log, one line per request: time, method, path (uuids kept), the status
or `cut`, and the response bytes. The log NEVER contains Authorization headers,
cookies, tokens, passwords or request/response bodies; neither has stdout.

Known behavior and limits:
  - A faulted request's Content-Length body is drained before the synthesized
    response is written, so the peer's next request on the keep-alive
    connection is not parsed from the leftover bytes.
  - Detection is completion-only: the log line appears when the response
    completes, so rules cannot be flipped between a request's arrival and its
    response. Two concurrent creates complete together; flip rules on a timer
    (e.g. empty the rules file a couple of seconds after the first faulted
    POST lands) instead of on arrival.

Usage:
  internxt-fault-proxy.py --port 8787 --rules rules.txt --log requests.log
"""

import argparse
import http.client
import http.server
import json
import sys
import threading
import time
import urllib.parse

UPSTREAM_HOST = "gateway.internxt.com"
FORWARDED_HEADERS_BLOCKED = {"transfer-encoding", "content-length", "connection", "keep-alive", "host"}


def parse_rules(path):
    """Read the rules file fresh on every request. Returns (cut_all, [(prefix, kind, arg)])."""
    cut = False
    rules = []
    try:
        with open(path, encoding="utf-8") as handle:
            for raw in handle:
                line = raw.strip()
                if not line or line.startswith("#"):
                    continue
                parts = line.split(None, 2)
                if parts == ["cut"]:
                    cut = True
                elif parts[0].isdigit() and len(parts[0]) == 3 and parts[0][0] == "5" and len(parts) >= 2:
                    prefix = parts[1] if len(parts) == 2 else parts[2]
                    rules.append((prefix, parts[0], None))
                elif parts[0] == "delay" and len(parts) == 3:
                    rules.append((parts[2], "delay", int(parts[1])))
    except OSError:
        pass
    # Longest matching prefix decides; a bare `cut` cuts everything not matched by a 5xx/delay rule.
    rules.sort(key=lambda rule: -len(rule[0]))
    return cut, rules


def match(rules, path):
    for prefix, kind, arg in rules:
        if path.startswith(prefix):
            return kind, arg
    return None, None


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "internxt-fault-proxy/1"
    rules_path = None
    log_path = None
    log_lock = threading.Lock()

    def log_message(self, fmt, *args):  # default stderr chatter off
        pass

    def do_request(self):
        parsed = urllib.parse.urlsplit(self.path)
        path_with_query = self.path
        cut_all, rules = parse_rules(self.rules_path)
        kind, arg = match(rules, parsed.path)
        if kind is None and cut_all:
            kind, arg = "cut", None

        if kind == "cut":
            self.close_connection = True
            self.log_line("cut", path_with_query, 0)
            self.wfile.close()
            return

        if kind == "delay":
            time.sleep(arg / 1000.0)

        if kind is not None and kind[0] == "5":
            # Drain the request body first so the peer's next keep-alive request
            # is not parsed from the leftover bytes.
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            body = json.dumps({"error": "upstream", "retryable": True, "fault": f"proxy-{kind}"}).encode()
            self.send_response(int(kind))
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            self.log_line(int(kind), path_with_query, len(body))
            return

        # Pass-through: forward verbatim, answer with the upstream status, headers and body.
        length = int(self.headers.get("Content-Length") or 0)
        payload = self.rfile.read(length) if length else None
        connection = http.client.HTTPSConnection(UPSTREAM_HOST, timeout=300)
        try:
            headers = {
                name: value
                for name, value in self.headers.items()
                if name.lower() not in FORWARDED_HEADERS_BLOCKED
            }
            connection.request(self.command, path_with_query, body=payload, headers=headers)
            response = connection.getresponse()
            data = response.read()
            self.send_response(response.status)
            for name, value in response.getheaders():
                if name.lower() not in FORWARDED_HEADERS_BLOCKED:
                    self.send_header(name, value)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            self.log_line(response.status, path_with_query, len(data))
        except (OSError, http.client.HTTPException):
            self.close_connection = True
            self.log_line("upstream-error", path_with_query, 0)
            try:
                self.send_error(502)
            except OSError:
                pass
        finally:
            connection.close()

    do_GET = do_request
    do_POST = do_request
    do_PUT = do_request
    do_PATCH = do_request
    do_DELETE = do_request
    do_HEAD = do_request
    do_OPTIONS = do_request

    def log_line(self, status, path, nbytes):
        stamp = time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime()) + f".{int((time.time() % 1) * 1000):03d}Z"
        line = f"{stamp} {self.command} {path} {status} {nbytes}\n"
        with Handler.log_lock:
            with open(self.log_path, "a", encoding="utf-8") as handle:
                handle.write(line)


def main():
    parser = argparse.ArgumentParser(description="Fault proxy in front of gateway.internxt.com (tests only).")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--rules", required=True, help="rules file, re-read on every request")
    parser.add_argument("--log", required=True, help="request log file (no headers, no bodies)")
    args = parser.parse_args()

    Handler.rules_path = args.rules
    Handler.log_path = args.log
    server = http.server.ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print(f"internxt-fault-proxy on 127.0.0.1:{args.port} -> https://{UPSTREAM_HOST}, rules {args.rules}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        sys.exit(0)


if __name__ == "__main__":
    main()
