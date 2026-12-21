"""Loopback demo only. One SQLite row per credited message, committed before receipt."""
import argparse
import asyncio
from collections import Counter
from datetime import datetime
import json
from pathlib import Path
import socket
import sqlite3
import ssl
import time

from aiohttp import web, WSMsgType


class Receiver:
    def __init__(self, args):
        self.args = args
        self.db = sqlite3.connect(args.db)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("CREATE TABLE IF NOT EXISTS records(event, participant, id, body, "
                        "PRIMARY KEY(event, participant, id))")
        self.clients = {}
        self.counts = Counter()
        self.down_until = 0
        self.latency = []
        self.started = time.monotonic()
        self.busy = 0

    def config(self):
        config = json.loads(self.args.config.read_text(encoding="utf-8-sig"))
        if self.args.ready or self.args.port != 8765:
            config["uploadUrl"] = config["uploadUrl"].replace(":8765/", f":{self.args.port}/")
        if self.args.http:
            config["schemaVersion"] = 1
            config["uploadUrl"] = config["uploadUrl"].replace("ws:", "http:")
        if self.args.tls:
            config["uploadUrl"] = config["uploadUrl"].replace("://", "s://")
        return config

    async def fetch(self, request):
        self.counts["gets"] += 1
        return web.json_response(self.config())

    def commit(self, batch):
        start = time.monotonic()
        receipts = []
        new = []
        with self.db:
            for message in batch["messages"]:
                key = (batch["eventId"], batch["participantId"], message["id"])
                previous = self.db.execute("SELECT body FROM records WHERE event=? AND participant=? AND id=?",
                                           key).fetchone()
                if previous and json.loads(previous[0]) != message:
                    raise web.HTTPConflict()
                inserted = self.db.execute("INSERT OR IGNORE INTO records VALUES (?,?,?,?)",
                                           (*key, json.dumps(message))).rowcount
                result = "accepted" if inserted else "duplicate"
                receipts.append(dict(id=message["id"], result=result))
                if inserted:
                    new.append(message)
                else:
                    self.counts["duplicates"] += 1
        self.busy += time.monotonic() - start
        self.counts["write_transactions"] += bool(new)
        for message in new:
            self.counts[message["kind"]] += 1
            if message["kind"] == "observation":
                self.latency.append(time.time() - datetime.fromisoformat(message["createdAt"]).timestamp())
            if not self.args.load:
                print("StreamRS", batch["participantId"], message, flush=True)
        return dict(schemaVersion=1, submissionId=batch["submissionId"], receipts=receipts)

    def fail(self, batch):
        if self.args.drop and any(m["kind"] == "observation" and (not self.args.load or m["sequence"] == 3)
                                  for m in batch["messages"]):
            self.args.drop = False
            self.down_until = time.monotonic() + self.args.outage
            for connection in list(self.clients):
                asyncio.create_task(connection.close())
            return True
        return False

    async def deliver(self, request):
        is_ws = request.method == "GET"
        self.counts["upgrades_requested" if is_ws else "posts"] += 1
        if time.monotonic() < self.down_until:
            raise web.HTTPServiceUnavailable()
        if not is_ws:
            batch = await request.json()
            reply = self.commit(batch)
            if self.fail(batch):
                request.transport.abort()
            return web.json_response(reply)
        ws = web.WebSocketResponse(max_msg_size=4194304, compress=False)
        await ws.prepare(request)
        self.counts["upgrades"] += 1
        self.clients[ws] = None
        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    break
                self.counts["messages"] += 1
                if time.monotonic() < self.down_until:
                    break
                batch = msg.json()
                self.clients[ws] = batch["configNonce"]
                reply = self.commit(batch)
                if self.fail(batch):
                    request.transport.abort()
                    break
                await ws.send_json(reply)
        finally:
            del self.clients[ws]
        return ws

    async def watch(self, app):
        last = {}
        while True:
            await asyncio.sleep(.25)
            if self.args.load:
                continue
            try:
                config = self.config()
            except (OSError, ValueError):
                continue
            for ws, base in list(self.clients.items()):
                pair = (base, config["configNonce"])
                if base and base != pair[1] and last.get(ws) != pair:
                    try:
                        await ws.send_json(dict(schemaVersion=1, baseConfigNonce=base, replacementConfig=config))
                        last[ws] = pair
                    except ConnectionError:
                        pass
            last = {k: v for k, v in last.items() if k in self.clients}

    async def stats(self, request):
        ordered = sorted(self.latency)
        return web.json_response(dict(self.counts, open=len(self.clients), writes=self.db.total_changes,
            uptime=time.monotonic() - self.started, commit_seconds=self.busy,
            p50=ordered[len(ordered)//2] if ordered else 0,
            p95=ordered[int(len(ordered)*.95)] if ordered else 0,
            maximum=max(ordered, default=0)))

    async def records(self, request):
        return web.json_response([json.loads(row[0]) for row in self.db.execute("SELECT body FROM records ORDER BY rowid")])


async def background(app):
    loop = asyncio.get_running_loop()

    def report_error(loop, context):
        # Windows reports forced socket resets during the intentional outage.
        if not isinstance(context.get("exception"), ConnectionResetError):
            loop.default_exception_handler(context)

    loop.set_exception_handler(report_error)
    task = asyncio.create_task(receiver.watch(app))
    yield
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)
    receiver.db.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("config", type=Path)
    parser.add_argument("--db", default=":memory:")
    parser.add_argument("--http", action="store_true")
    parser.add_argument("--tls", action="store_true")
    parser.add_argument("--load", action="store_true")
    parser.add_argument("--drop", action="store_true")
    parser.add_argument("--outage", type=float, default=0)
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--ready", type=Path)
    args = parser.parse_args()
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0 if args.ready else args.port))
    args.port = listener.getsockname()[1]
    context = None
    if args.tls:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain("build/ws-cert.pem", "build/ws-key.pem")
    receiver = Receiver(args)
    app = web.Application(client_max_size=4194304)
    app.cleanup_ctx.append(background)
    app.add_routes([web.get("/config", receiver.fetch), web.get("/stats", receiver.stats),
                    web.get("/records", receiver.records), web.get("/live", receiver.deliver),
                    web.post("/live", receiver.deliver)])
    def ready(message):
        if args.ready:
            args.ready.write_text(str(args.port))
        print(message, flush=True)

    web.run_app(app, sock=listener, ssl_context=context, print=ready)
