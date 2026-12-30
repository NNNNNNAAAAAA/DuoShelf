"""Offline checker. Reads only captured result, audit, UI and sha256sum files. Never calls ADB."""
import argparse
from collections import Counter
import html
import hashlib
import json
from pathlib import Path
import re
import sys


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    data = Path(path).read_bytes()
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16")
    return data.decode("utf-8-sig")


def checksums(path):
    items = {}
    for line in read(path).splitlines():
        if not line.strip():
            continue
        match = re.fullmatch(r"([a-fA-F0-9]{64})\s+[*]?(.+)", line)
        require(match, "Not a sha256sum line: " + line)
        name = match[2]
        require(name not in items, "Duplicate path in sha256sum list")
        items[name] = match[1].lower()
    return items


def verify(args):
    record = json.loads(read(args.result))
    require(record["senderUid"] != record["targetUid"], "Expected distinct UIDs")
    require(record["target"] in ("cn.duoshelf", "cn.duoshelf.qa"), "Unexpected target")
    require(not args.test or record["test"] == args.test, "Stale result from another test")
    require(not args.target or record["target"] == args.target, "Stale result from another target")
    require(not args.route or record["route"] == args.route, "Unexpected route")
    kind = record["test"]
    summary = {k: record[k] for k in ("id", "test", "target", "senderUid", "targetUid", "status")}
    if kind == "resolver":
        require(record["status"] == "queried", "Resolver query failed")
        groups = {}
        for row in record["resolver"]:
            action = row["action"].split(".")[-1]
            group = groups.setdefault(action, {})
            require(row["type"] not in group, "Duplicate resolver row")
            group[row["type"]] = row["matches"]
        require(set(groups) == {"VIEW", "SEND", "SEND_MULTIPLE"}, "Missing share actions")
        for action in groups:
            require(len(groups[action]) >= 25, "Incomplete MIME matrix for " + action)
        require(not groups["VIEW"].get("https", True), "Web links should not be claimed")
        for item in args.match:
            action, mime = item.split("=", 1)
            require(groups[action].get(mime), "Resolver missing " + item)
        for item in args.no_match:
            action, mime = item.split("=", 1)
            require(groups[action].get(mime) is False, "Unexpected resolver result " + item)
        summary["resolved"] = {key: [k for k, v in group.items() if v] for key, group in groups.items()}
        return summary

    require(record["status"] == args.status, "Unexpected status: " + str(record))
    if args.status == "sent":
        if record["route"] == "implicit":
            require(record["matches"], "No implicit receiver")
        if kind in ("denied", "denied-view"):
            require(not record["readFlag"] and record["directGrants"] == 0, "Negative case has read access")
        if kind in ("send-extra", "multiple-extra"):
            require(record["extraStream"] and record["directGrants"] == len(record["files"]),
                    "Expected explicitly granted EXTRA_STREAM")
        if kind in ("send-clip", "multiple-clip"):
            require(not record["extraStream"] and record["clipCount"] == len(record["files"]),
                    "Expected ClipData-only URI list")
        if kind in ("send-both", "multiple", "duplicate-names"):
            require(record["extraStream"] and record["clipCount"] == len(record["files"]), "Missing URI carriers")
        if kind in ("short", "long", "zero-long"):
            file, = record["files"]
            if kind == "short":
                require(file["bytes"] == 3 < file["declaredBytes"], "Expected three actual bytes")
            else:
                require(file["bytes"] > file["declaredBytes"] >= 0, "Expected undeclared trailing bytes")
                require((file["declaredBytes"] == 0) == (kind == "zero-long"), "Wrong SIZE metadata")
        if kind == "view-no-name":
            file, = record["files"]
            require(record["action"] == "android.intent.action.VIEW" and file["name"] is None and
                    file["mime"] == record["mime"] == "image/png" and file["bytes"] > 0,
                    "Expected PNG with a null display name")
        if kind == "view-xhtml":
            file, = record["files"]
            require(record["action"] == "android.intent.action.VIEW" and file["name"] is None and
                    file["mime"] == record["mime"] == "application/xhtml+xml" and file["bytes"] > 0,
                    "Expected XHTML with a null display name")
        if kind == "view-bin":
            require(record["mime"] == "application/octet-stream" and record["files"][0]["name"].endswith(".txt"),
                    "Expected generic MIME with a text filename")
        view_types = {"view-pdf": (".pdf", "application/pdf"), "view-epub": (".epub", "application/epub+zip"),
                      "view-docx": (".docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                      "view-once-md": (".md", "text/markdown"),
                      "view-once-html": (".html", "text/html"),
                      "view-code": (".kt", "application/octet-stream")}
        if kind in view_types:
            suffix, expected_mime = view_types[kind]
            file, = record["files"]
            require(record["action"] == "android.intent.action.VIEW" and file["name"].endswith(suffix),
                    "Expected VIEW and matching extension")
            require(file["mime"] == record["mime"] == expected_mime and file["bytes"] > 0,
                    "Unexpected fixture MIME or empty content")
        if kind.startswith("view-once-"):
            file, = record["files"]
            require(record["action"] == "android.intent.action.VIEW" and file["singleUse"] and
                    file["key"] == kind[5:] and file["sha256"] and not file["reopenedSha256"],
                    "Expected a single-use viewer input")
        if kind == "view-changing":
            file, = record["files"]
            require(file["name"] == "变化文本.txt" and file["bytes"] == file["declaredBytes"] == 307200,
                    "Unexpected revision metadata")
            require(file["sha256"] == "e6677c515a566a6afdc78c4464f203272836ecabdfe3bdc948f244ad0af4c871"
                    and file["reopenedSha256"] == "5b2a0b8231630300bc2daec84708feab315fa65e036e6992b683a131a93fb957",
                    "Expected distinct revisions with the given hashes")
        if kind == "multiple-empty":
            require(record["action"] == "android.intent.action.SEND_MULTIPLE" and record["mime"] == "*/*" and
                    record["extraStream"] and record["clipCount"] == 3, "Expected mixed batch on both URI carriers")
            samples = {f["key"]: f for f in record["files"]}
            require(len(record["files"]) == 3 and set(samples) == {"binary", "zero", "batchtext"},
                    "Unexpected batch members")
            payloads = {"binary": bytes((i * 37 + (i >> 8)) & 255 for i in range(131073)),
                        "zero": b"", "batchtext": "批量文件交接\nDuoShelf-BATCH-307\n".encode("utf-8")}
            for key, data in payloads.items():
                sample = samples[key]
                require(sample["declaredBytes"] == sample["bytes"] == len(data), "Bad declared size of " + key)
                require(sample["sha256"] == hashlib.sha256(data).hexdigest(), "Bad batch payload for " + key)
        if kind == "duplicate-names":
            require(len(set(f["name"] for f in record["files"])) == 1, "Names must match")
            require(len(set(f["sha256"] for f in record["files"])) == 2, "Fixture content must differ")
    if args.audit:
        history = [json.loads(line) for line in read(args.audit).splitlines() if line.strip()]
        run = [item for item in history if item["id"] == record["id"]]
        require(any(item["event"] == "sender-start" for item in run), "Audit does not match run")
        opened = [item for item in run if item["event"] == "open"]
        keys = set(item["key"] for item in opened if item["callerUid"] == record["targetUid"])
        summary["events"] = dict(Counter(item["event"] for item in run))
        summary["openedByTarget"] = sorted(keys)
        if args.access == "opened":
            required = {f["key"] for f in record["files"]}
            require(required and keys == required, "Required target UID reads did not occur")
        elif args.access in ("opened-once", "changed"):
            require(kind.startswith("view-once-") or kind == "view-changing", "Expected an audited revision fixture")
            file, = record["files"]
            accesses = [event for event in run if event["event"].startswith("open")]
            require(accesses and all(item["callerUid"] == record["targetUid"] and item["key"] == file["key"]
                                     for item in accesses), "Unexpected reader identity")
            sequence = [item["event"] for item in accesses]
            if args.access == "opened-once":
                require(sequence == ["open", "open-first"], "Expected exactly one successful origin open")
            else:
                require(kind == "view-changing" and len(opened) >= 2 and
                        sequence.count("open-first") == 1 and sequence.count("open-changed") == len(opened) - 1,
                        "Expected an observed change when reopening the same URI")
        elif args.access == "no-open":
            require(not opened, "Provider opened for a rejected request")
        elif args.access == "query-cancelled":
            require(kind == "cancel-query" and not opened, "The metadata-only request must never be opened")
            queries = [event for event in run if event["event"].startswith("query-") and
                       event["callerUid"] == record["targetUid"]]
            require([event["event"] for event in queries] == ["query-start", "query-cancelled"],
                    "Expected the receiver to cancel its own pending metadata query")
            delay = queries[1]["elapsedMs"] - queries[0]["elapsedMs"]
            require(0 <= delay < 15000, "Cancellation was not received within the 15 s deadline")
            summary["queryDurationMs"] = delay
        elif args.access == "pipe-closed":
            require("slow" in keys and "pipe-start" in summary["events"] and "pipe-closed" in summary["events"],
                    "Need evidence of closed pipe after transfer began")
            require("pipe-complete" not in summary["events"], "An 8 MiB copy ran to completion")
    else:
        require(not args.access, "--access requires --audit")
    if args.contains:
        require(args.ui, "--contains requires --ui")
        text = html.unescape(read(args.ui))
        for marker in args.contains:
            require(marker in text, "Missing UI marker: " + marker)
    if args.saved or args.unchanged:
        require(args.before and args.after, "Pass --before and --after sha256sum lists")
        before, after = checksums(args.before), checksums(args.after)
        require(all(after.get(path) == digest for path, digest in before.items()),
                "Existing file changed, disappeared, or was renamed")
        new = {path: digest for path, digest in after.items() if path not in before}
        if args.unchanged:
            require(not new, "New or partial files appeared after cancellation/refusal")
        else:
            expected = [file["sha256"] for file in record["files"]]
            if not expected and "text" in record:
                expected = [hashlib.sha256(record["text"].encode("utf-8")).hexdigest()]
            require(expected and None not in expected, "No deterministic saved-file payload for this case")
            require(Counter(expected) == Counter(new.values()), "Saved file bytes or counts differ")
            if args.keep_names:
                actual = Counter(name.rsplit("/", 1)[-1] for name in new)
                require(actual == Counter(f["name"] for f in record["files"]), "Original names not preserved")
        summary["newFiles"] = new
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("result")
    parser.add_argument("--target")
    parser.add_argument("--route", choices=("explicit", "implicit"))
    parser.add_argument("--test")
    parser.add_argument("--status", choices=("sent", "blocked", "unresolved"), default="sent")
    parser.add_argument("--match", action="append", default=[], metavar="ACTION=MIME")
    parser.add_argument("--no-match", action="append", default=[], metavar="ACTION=MIME")
    parser.add_argument("--audit")
    parser.add_argument("--access", choices=("opened", "no-open", "pipe-closed", "query-cancelled", "opened-once", "changed"))
    parser.add_argument("--ui")
    parser.add_argument("--contains", action="append", default=[])
    check = parser.add_mutually_exclusive_group()
    check.add_argument("--saved", action="store_true")
    check.add_argument("--unchanged", action="store_true")
    parser.add_argument("--keep-names", action="store_true")
    parser.add_argument("--before")
    parser.add_argument("--after")
    try:
        print(json.dumps(verify(parser.parse_args()), ensure_ascii=False))
    except (OSError, ValueError, KeyError) as error:
        print("FAIL", error, file=sys.stderr)
        sys.exit(1)
